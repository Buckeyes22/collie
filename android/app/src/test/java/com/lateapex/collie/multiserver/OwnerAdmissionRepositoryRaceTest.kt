package com.lateapex.collie.multiserver

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.AuthorityInvalidation
import com.lateapex.collie.data.AuthorityRefusal
import com.lateapex.collie.data.CipherEnvelope
import com.lateapex.collie.data.EncryptedServerRegistryStore
import com.lateapex.collie.data.OfflineContentStore
import com.lateapex.collie.data.RetainedReadDatabase
import com.lateapex.collie.data.SecretCipher
import com.lateapex.collie.data.ServerRegistryStore
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.OwnerAdmissionCoordinator
import com.lateapex.collie.data.RegistryServerConnectionStore
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.CollieApiClient
import com.lateapex.collie.network.OriginValidator
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OwnerAdmissionRepositoryRaceTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun accessDenialFencesSiblingWritesAndCallbacksRunOutsideRepositoryLocks() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val (registry, server, store) = registryFor(endpoint)
            val coordinator = OwnerAdmissionCoordinator()
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val b = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            try {
                val actorA = a.readContext()!!
                val actorB = b.readContext()!!
                endpoint.success(snapshot("lead-a", "1", authorized = true))
                assertTrue(runBlocking { a.snapshot(expectedContext = actorA) } is ApiResult.Success)
                endpoint.success(snapshot("lead-a", "1", authorized = true))
                assertTrue(runBlocking { b.snapshot(expectedContext = actorB) } is ApiResult.Success)

                val callbackReturned = CountDownLatch(1)
                val callbackProbeCompleted = AtomicReference<Boolean>()
                a.onAuthorityRetired {
                    val probe = Thread { callbackProbeCompleted.set(a.writesAllowed()) }
                    probe.start()
                    callbackReturned.countDown()
                    check(probe.joinBounded(2_000)) { "repository lock remained held across owner callback" }
                    check(callbackProbeCompleted.get() == false)
                }.use {
                    endpoint.gatewayForbidden()
                    assertTrue(runBlocking { a.snapshot(expectedContext = a.readContext()) } is ApiResult.Failure)
                }
                assertTrue(callbackReturned.await(1, TimeUnit.SECONDS))
                assertEquals(false, callbackProbeCompleted.get())
                assertFalse(a.isCurrent(actorA))
                assertFalse(b.isCurrent(actorB))
                val dispatchedBeforeRefusal = endpoint.server.requestCount
                assertTrue(runBlocking { b.focusPane(PaneAddress(paneId = "workspace:shared-pane")) } is ApiResult.Failure)
                assertEquals(dispatchedBeforeRefusal, endpoint.server.requestCount)

                // All original lane ACKs settled. A fresh read actor can recover, while write
                // authority remains unverified until that actor gets its own successful snapshot.
                val freshB = b.readContext()
                assertNotNull(freshB)
                assertFalse(b.writesAllowed())
                endpoint.success(snapshot("lead-a", "1", authorized = true))
                assertTrue(runBlocking { b.snapshot(expectedContext = freshB) } is ApiResult.Success)
                assertTrue(b.writesAllowed())
            } finally {
                a.dispose()
                b.dispose()
                (store as AutoCloseable).close()
            }
        }
    }

    @Test fun sharedControlBaselineClosesSiblingWhoseLocalBaselineWasNeverSet() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val (_, _, store) = registryFor(endpoint)
            val coordinator = OwnerAdmissionCoordinator()
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val b = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            try {
                val actorA = a.readContext()!!
                val actorB = b.readContext()!!
                endpoint.success(snapshot("lead-a", "1", authorized = true))
                assertTrue(runBlocking { a.snapshot(expectedContext = actorA) } is ApiResult.Success)
                // B has captured an original actor but has not observed a local authority baseline.
                assertTrue(b.isCurrent(actorB))

                endpoint.success(snapshot("lead-a", "2", authorized = true))
                assertTrue(runBlocking { a.snapshot(expectedContext = a.readContext()) } is ApiResult.Failure)
                assertFalse(a.isCurrent(actorA))
                assertFalse(b.isCurrent(actorB))
                val freshB = b.readContext()
                assertNotNull(freshB)
                assertFalse(b.writesAllowed())
            } finally {
                a.dispose()
                b.dispose()
                (store as AutoCloseable).close()
            }
        }
    }

    @Test fun delayedOldDenialCannotReplaceOrReopenFrozenSuccessorOwner() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val (registry, server, store) = registryFor(endpoint)
            val coordinator = OwnerAdmissionCoordinator()
            val api = CollieApiClient(fixture.client, json)
            val oldLane = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val sibling = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val oldActor = oldLane.readContext()!!
            sibling.readContext()!!
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            oldLane.beforeConnectionResultPublicationForTesting = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            val oldResult = AtomicReference<ApiResult<*>>()
            val failure = AtomicReference<Throwable?>()
            val successorCloseEntered = CountDownLatch(1)
            val releaseSuccessorClose = CountDownLatch(1)
            val worker = Thread {
                try {
                    endpoint.gatewayForbidden()
                    oldResult.set(runBlocking { oldLane.snapshot(expectedContext = oldActor) })
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            val successor = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val successorPeer = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            successor.onAuthorityRetired { event ->
                if (event.reason == com.lateapex.collie.data.AuthorityInvalidation.ACCESS_FROZEN) {
                    successorCloseEntered.countDown()
                    check(releaseSuccessorClose.await(5, TimeUnit.SECONDS))
                }
            }
            val successorResult = AtomicReference<ApiResult<*>>()
            val successorFailure = AtomicReference<Throwable?>()
            val successorActorRef = AtomicReference<com.lateapex.collie.data.ScopedReadContext?>()
            val successorWorker = Thread {
                try {
                    endpoint.gatewayForbidden()
                    val context = requireNotNull(successorActorRef.get())
                    successorResult.set(runBlocking { successor.snapshot(expectedContext = context) })
                } catch (error: Throwable) {
                    successorFailure.set(error)
                }
            }
            try {
                worker.start()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val prior = store.captureServerCommitted()
                assertTrue(registry.replaceCredential(prior, Connection(server.normalizedBaseUrl, "phone successor", "new-token"))
                    is com.lateapex.collie.data.RegistryMutationResult.Committed)
                val successorActor = successor.readContext()!!
                successorActorRef.set(successorActor)
                successorPeer.readContext()!!
                assertEquals("new-token", successorActor.connection.token)
                successorWorker.start()
                assertTrue(successorCloseEntered.await(5, TimeUnit.SECONDS))
                assertFalse(successor.isCurrent(successorActor))
                assertNull(successor.readContext())
                // The old denial passed its preflight before replacement, but arrives while the
                // successor's owner batch is still awaiting its exact callback ACK.
                release.countDown()
                worker.join(5_000)
                assertFalse(worker.isAlive)
                assertNull(failure.get())
                assertTrue(oldResult.get() is ApiResult.Failure)
                assertNull(successor.readContext())
                releaseSuccessorClose.countDown()
                successorWorker.join(5_000)
                assertFalse(successorWorker.isAlive)
                assertNull(successorFailure.get())
                assertTrue(successorResult.get() is ApiResult.Failure)
                assertFalse(successor.isCurrent(successorActor))
                assertNotNull(successor.readContext())
            } finally {
                release.countDown()
                releaseSuccessorClose.countDown()
                worker.join(5_000)
                successorWorker.join(5_000)
                oldLane.dispose()
                sibling.dispose()
                successor.dispose()
                successorPeer.dispose()
                (store as AutoCloseable).close()
            }
        }
    }

    @Test fun pairingRetirementRemovesOnlyActiveRegistryCredential() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val (registry, server, store) = registryFor(endpoint)
            val repository = CollieRepository(CollieApiClient(fixture.client, json), store, OriginValidator(),
                ownerAdmissionCoordinator = OwnerAdmissionCoordinator())
            try {
                val actor = repository.readContext()!!
                endpoint.pairingDenied()
                assertTrue(runBlocking { repository.snapshot(expectedContext = actor) } is ApiResult.Failure)
                val retired = requireNotNull(registry.capture().find(server.id))
                assertNull(retired.activeConnection)
                assertNull(retired.credentialIncarnationId)
                assertEquals(server.friendlyName, retired.savedServer.friendlyName)
                assertEquals(server.colorKey, retired.savedServer.colorKey)
                assertNull(store.captureServerCommitted().connection)
            } finally {
                repository.dispose()
                (store as AutoCloseable).close()
            }
        }
    }

    @Test fun accessDenialAndOrdinaryFailurePreserveOtherSavedServerAuthority() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpointA = fixture.endpoints[0]
            val endpointB = fixture.endpoints[1]
            val (registry, _, storeA) = registryFor(endpointA)
            val serverB = SavedServer(ServerId.random(), "B", Connection(CollieOrigin(endpointB.baseUrl), "phone", endpointB.identity.token))
            registry.insert(serverB, "22345678-1234-1234-1234-123456789abc")
            val storeB = RegistryServerConnectionStore(registry, serverB.id)
            val coordinator = OwnerAdmissionCoordinator()
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, storeA, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val peerA = CollieRepository(api, storeA, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val b = CollieRepository(api, storeB, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            try {
                val actorA = a.readContext()!!
                val peerActorA = peerA.readContext()!!
                val actorB = b.readContext()!!
                endpointB.success(snapshot("lead-b", "1", authorized = true))
                assertTrue(runBlocking { b.snapshot(expectedContext = actorB) } is ApiResult.Success)
                endpointA.errorResponse(503, "gateway", "unavailable")
                assertTrue(runBlocking { a.snapshot(expectedContext = actorA) } is ApiResult.Failure)
                assertTrue(peerA.isCurrent(peerActorA))
                assertTrue(b.isCurrent(actorB))
                assertTrue(b.writesAllowed())
                endpointA.gatewayForbidden()
                assertTrue(runBlocking { a.snapshot(expectedContext = actorA) } is ApiResult.Failure)
                assertFalse(peerA.isCurrent(peerActorA))
                assertTrue(b.isCurrent(actorB))
                assertTrue(b.writesAllowed())
            } finally { a.dispose(); peerA.dispose(); b.dispose(); storeA.close(); storeB.close() }
        }
    }

    @Test fun explicitProxyAndControlTransitionsRetireEveryOriginalLaneWithoutDispatch() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val (_, _, store) = registryFor(endpoint)
            val coordinator = OwnerAdmissionCoordinator()
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val b = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            try {
                val oldA = a.readContext()!!
                val oldB = b.readContext()!!
                val requests = endpoint.server.requestCount
                a.proxyIdentityChanged()
                assertFalse(a.isCurrent(oldA))
                assertFalse(b.isCurrent(oldB))
                val freshA = a.readContext()!!
                val freshB = b.readContext()!!
                a.setLeadEpoch(7)
                assertFalse(a.isCurrent(freshA))
                assertFalse(b.isCurrent(freshB))
                assertEquals(7L, b.readContext()!!.key.leadEpoch)
                assertEquals(requests, endpoint.server.requestCount)
            } finally { a.dispose(); b.dispose(); store.close() }
        }
    }

    @Test fun failedCredentialPersistencePermanentlyFencesSiblingThroughExplicitDemotion() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val cipher = ToggleCipher()
            val (registry, _, store) = registryFor(endpoint, cipher)
            val coordinator = OwnerAdmissionCoordinator()
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val b = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            try {
                val actorA = a.readContext()!!
                val actorB = b.readContext()!!
                cipher.failEncryption = true
                a.demoteToReadOnly()
                assertNotNull(registry.capture().records.single().activeConnection)
                assertNotNull(a.credentialRetirementFailure)
                assertFalse(a.isCurrent(actorA))
                assertFalse(b.isCurrent(actorB))
                assertNull(a.readContext())
                assertNull(b.readContext())
                val requests = endpoint.server.requestCount
                assertTrue(runBlocking { b.snapshot(expectedContext = actorB) } is ApiResult.Failure)
                assertEquals(requests, endpoint.server.requestCount)
            } finally { cipher.failEncryption = false; a.dispose(); b.dispose(); store.close() }
        }
    }

    @Test fun originalRefusalFactsReachEveryLaneWithoutResponseMessage() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val (_, _, store) = registryFor(endpoint)
            val coordinator = OwnerAdmissionCoordinator()
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val b = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val refusalA = AtomicReference<AuthorityRefusal?>()
            val refusalB = AtomicReference<AuthorityRefusal?>()
            a.onAuthorityRetired { if (it.reason == AuthorityInvalidation.ACCESS_FROZEN) refusalA.set(it.refusal) }
            b.onAuthorityRetired { if (it.reason == AuthorityInvalidation.ACCESS_FROZEN) refusalB.set(it.refusal) }
            try {
                val actor = a.readContext()!!
                b.readContext()!!
                endpoint.gatewayForbidden()
                val result = runBlocking { a.snapshot(expectedContext = actor) } as ApiResult.Failure
                val expected = AuthorityRefusal.from(result.error)
                assertNotNull(expected)
                assertEquals(expected, refusalA.get())
                assertEquals(expected, refusalB.get())
                assertEquals(expected!!.source, (b.accessFailure as com.lateapex.collie.network.ApiFailure.Http).source)
                assertNull((b.accessFailure as com.lateapex.collie.network.ApiFailure.Http).message)
            } finally { a.dispose(); b.dispose(); store.close() }
        }
    }

    @Test fun failedOriginalCleanupSurvivesOverlappingControlAndReentrantDisposal() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val (_, _, store) = registryFor(endpoint)
            val coordinator = OwnerAdmissionCoordinator()
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val b = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            var allowOriginalCleanup = false
            var nestedClose = false
            var originalAttempts = 0
            a.onAuthorityRetired { event ->
                if (event.reason == AuthorityInvalidation.ACCESS_FROZEN) {
                    originalAttempts++
                    if (!nestedClose) {
                        nestedClose = true
                        // A newer batch is delivered before the original work reaches its sibling.
                        b.setLeadEpoch(9)
                        a.dispose()
                    }
                    check(allowOriginalCleanup) { "Original owner cleanup is unavailable" }
                }
            }
            try {
                val actorA = a.readContext()!!
                val actorB = b.readContext()!!
                endpoint.gatewayForbidden()
                assertTrue(runBlocking { a.snapshot(expectedContext = actorA) } is ApiResult.Failure)
                assertFalse(a.disposalComplete)
                assertNull(b.readContext())
                assertFalse(b.isCurrent(actorB))
                a.dispose()
                assertFalse(a.disposalComplete)
                assertNull(b.readContext())
                allowOriginalCleanup = true
                a.dispose()
                assertTrue(a.disposalComplete)
                assertTrue(originalAttempts >= 3)
                assertNotNull(b.readContext())
                assertFalse(b.writesAllowed())
                a.dispose()
            } finally { allowOriginalCleanup = true; a.dispose(); b.dispose(); store.close() }
        }
    }

    @Test fun falseOwnerStorageCleanupKeepsDisposalIncompleteUntilExactRetrySucceeds() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val (_, _, store) = registryFor(endpoint)
            val context: Context = ApplicationProvider.getApplicationContext()
            val blocked = File(context.noBackupFilesDir, "blocked-owner-cleanup-${UUID.randomUUID()}")
            blocked.writeText("not a directory")
            val offline = OfflineContentStore(RetainedReadDatabase(context, ToggleCipher(), directory = blocked))
            val coordinator = OwnerAdmissionCoordinator()
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, store, OriginValidator(), offlineContentStore = offline,
                ownerAdmissionCoordinator = coordinator)
            val b = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            // The production projection publishes serially in registration order. This trailing
            // observer proves both repositories' committed-retirement callbacks have finished.
            val retirementPublished = CountDownLatch(1)
            val publication = store.observeCommitted { if (it.connection == null) retirementPublished.countDown() }
            try {
                val actor = a.readContext()!!
                b.readContext()!!
                endpoint.pairingDenied()
                assertTrue(runBlocking { a.snapshot(expectedContext = actor) } is ApiResult.Failure)
                assertTrue(retirementPublished.await(5, TimeUnit.SECONDS))
                a.dispose()
                assertFalse(a.disposalComplete)
                assertNull(b.readContext())
                check(blocked.delete())
                a.dispose()
                assertTrue(a.disposalComplete)
                assertNull(b.readContext()) // Permanent credential retirement never reopens.
            } finally { publication.close(); blocked.deleteRecursively(); a.dispose(); b.dispose(); store.close() }
        }
    }

    @Test fun failedPredecessorCleanupRemainsRetryableAfterAuthorizedSuccessorAdoption() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val (registry, _, store) = registryFor(endpoint)
            val coordinator = OwnerAdmissionCoordinator()
            val api = CollieApiClient(fixture.client, json)
            val old = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val successor = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            var allowCleanup = false
            var oldOwnerEvents = 0
            val oldActor = old.readContext()!!
            old.onAuthorityRetired { event ->
                if (event.reason == AuthorityInvalidation.ACCESS_FROZEN) {
                    assertTrue(event.affects(oldActor))
                    oldOwnerEvents++
                    check(allowCleanup)
                }
            }
            try {
                endpoint.gatewayForbidden()
                assertTrue(runBlocking { old.snapshot(expectedContext = oldActor) } is ApiResult.Failure)
                assertNotNull(coordinator.pendingDelivery(old.laneId))
                registry.replaceCredential(store.captureServerCommitted(),
                    Connection(oldActor.connection.origin, "successor", "successor-token"))
                val fresh = successor.readContext()!!
                endpoint.success(snapshot("successor-lead", "1", authorized = true))
                assertTrue(runBlocking { successor.snapshot(expectedContext = fresh) } is ApiResult.Success)
                assertTrue(successor.writesAllowed())
                assertNotNull(coordinator.pendingDelivery(old.laneId))
                old.dispose()
                assertFalse(old.disposalComplete)
                assertTrue(successor.isCurrent(fresh))
                assertTrue(successor.writesAllowed())
                allowCleanup = true
                old.dispose()
                assertTrue(old.disposalComplete)
                assertTrue(oldOwnerEvents >= 3)
                assertTrue(successor.isCurrent(fresh))
                assertTrue(successor.writesAllowed())
                successor.dispose()
                assertEquals(0, store.observerCountForTesting)
            } finally { allowCleanup = true; old.dispose(); successor.dispose(); store.close() }
        }
    }

    @Test fun pairingDenialClosesOriginalLanesBeforeHeldCredentialPersistence() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val (_, _, store) = registryFor(endpoint, beforeCredentialReplacement = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            })
            val coordinator = OwnerAdmissionCoordinator()
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val b = CollieRepository(api, store, OriginValidator(), ownerAdmissionCoordinator = coordinator)
            val actorA = a.readContext()!!
            val actorB = b.readContext()!!
            val failures = AtomicReference<Throwable?>()
            val denial = Thread {
                try {
                    endpoint.pairingDenied()
                    runBlocking { a.snapshot(expectedContext = actorA) }
                } catch (error: Throwable) { failures.set(error) }
            }
            val sibling = Thread {
                try { runBlocking { b.snapshot(expectedContext = actorB) } }
                catch (error: Throwable) { failures.set(error) }
            }
            try {
                denial.start()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                // The delegating registry gate runs before its real encrypted backend lock.
                // Sibling committed reads remain available: this must fail with post-CAS closure.
                val pending = coordinator.pendingDelivery(b.laneId)
                assertNotNull("Owner closure must precede encryption/disk", pending)
                assertEquals(com.lateapex.collie.data.OwnerAdmissionCloseReason.PAIRING_RETIRED, pending!!.reason)
                assertFalse(b.isCurrent(actorB))
                val requests = endpoint.server.requestCount
                sibling.start()
                assertTrue("Fenced sibling must refuse before persistence is released", sibling.joinBounded(1_000))
                assertEquals(requests, endpoint.server.requestCount)
                release.countDown()
                denial.join(5_000); sibling.join(5_000)
                assertFalse(denial.isAlive); assertFalse(sibling.isAlive)
                assertNull(failures.get())
                assertEquals(requests, endpoint.server.requestCount)
                assertNull(b.readContext())
            } finally {
                release.countDown(); denial.join(5_000); sibling.join(5_000)
                a.dispose(); b.dispose(); store.close()
            }
        }
    }

    @Test fun concurrentAndReentrantDisposalAttemptsRunCleanupOnce() {
        MultiEndpointHttpsFixture().use { fixture ->
            val (_, _, store) = registryFor(fixture.endpoints.first())
            val repository = CollieRepository(CollieApiClient(fixture.client, json), store, OriginValidator(),
                ownerAdmissionCoordinator = OwnerAdmissionCoordinator())
            repository.readContext()!!
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val failures = AtomicReference<Throwable?>()
            var callbacks = 0
            repository.onAuthorityRetired { event ->
                if (event.reason == AuthorityInvalidation.SCOPE_CHANGED) {
                    callbacks++
                    repository.dispose()
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            val first = Thread { try { repository.dispose() } catch (error: Throwable) { failures.set(error) } }
            val second = Thread { try { repository.dispose() } catch (error: Throwable) { failures.set(error) } }
            try {
                first.start()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                second.start(); second.join(1_000)
                assertFalse(second.isAlive)
                assertEquals(1, callbacks)
                release.countDown(); first.join(5_000)
                assertFalse(first.isAlive)
                assertNull(failures.get())
                assertTrue(repository.disposalComplete)
                repository.dispose()
                assertEquals(1, callbacks)
                assertEquals(0, store.observerCountForTesting)
            } finally { release.countDown(); first.join(5_000); second.join(5_000); repository.dispose(); store.close() }
        }
    }

    private fun registryFor(
        endpoint: MultiEndpointHttpsFixture.Endpoint,
        cipher: ToggleCipher = ToggleCipher(),
        beforeCredentialReplacement: () -> Unit = {},
    ): Triple<ServerRegistryStore, SavedServer, RegistryServerConnectionStore> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val preferences = context.getSharedPreferences("owner-admission-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val encrypted = EncryptedServerRegistryStore(context, cipher, json, OriginValidator(), preferences)
        val registry = object : ServerRegistryStore by encrypted {
            override fun replaceCredential(expected: com.lateapex.collie.data.ServerConnectionWitness,
                replacement: Connection?): com.lateapex.collie.data.RegistryMutationResult {
                beforeCredentialReplacement()
                return encrypted.replaceCredential(expected, replacement)
            }
        }
        val server = SavedServer(ServerId.random(), "Owner", Connection(CollieOrigin(endpoint.baseUrl), "phone", endpoint.identity.token))
        registry.insert(server, "12345678-1234-1234-1234-123456789abc")
        return Triple(registry, server, RegistryServerConnectionStore(registry, server.id))
    }

    private class ToggleCipher : SecretCipher {
        var failEncryption = false
        override fun encrypt(plaintext: ByteArray): CipherEnvelope {
            check(!failEncryption) { "Registry persistence unavailable" }
            return CipherEnvelope(byteArrayOf(7), plaintext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray())
        }
        override fun decrypt(envelope: CipherEnvelope): ByteArray =
            envelope.ciphertext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }

    private fun snapshot(lead: String, epoch: String, authorized: Boolean): String =
        """{"bridge":"fixture","controlAuthority":{"leadId":"$lead","epoch":"$epoch"},"device":{"enforced":true,"authorized":$authorized},"agents":[],"shellPanes":[],"workspaces":[],"tabs":[],"sessions":[],"ts":1}"""

    private fun Thread.joinBounded(millis: Long): Boolean {
        join(millis)
        return !isAlive
    }
}
