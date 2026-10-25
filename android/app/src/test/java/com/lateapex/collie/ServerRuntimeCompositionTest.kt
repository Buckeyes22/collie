package com.lateapex.collie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.auth.ProxyHttpsFixture
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import com.lateapex.collie.network.*
import com.lateapex.collie.notifications.*
import com.lateapex.collie.ui.LaneCleanupResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class ServerRuntimeCompositionTest {
    @Test fun independentLanesMetadataAdditionReplacementAndRemovalUseActualComposition() {
        Fixture().use { f ->
            val a = f.insert(0)
            val manager = ServerRuntimeManager(f.registry, f.factory)
            val runtimeA = manager.find(a.serverId)!!
            val actors = runtimeA.lanes().map { it.repository.readContext(Scope(), "shared-pane")!! }
            assertEquals(3, actors.map { it.laneId }.toSet().size)
            runtimeA.lanes().zip(actors).forEach { (lane, actor) ->
                f.https.endpoints[0].success(f.https.endpoints[0].snapshotResponse())
                assertTrue(runBlocking { lane.repository.snapshot(Scope(), actor) } is ApiResult.Success)
                assertEquals("Bearer ${a.activeConnection!!.token}", f.https.endpoints[0].takeRequest()!!.headers["Authorization"])
                assertEquals(actor.savedServerCustodyRoute(), lane.repository.retentionScope(actor)!!.savedServerRoute)
            }
            f.registry.updateMetadata(a.serverId, null, ServerMetadataPatch(friendlyName = FieldUpdate.Set("renamed")))
            manager.reconcileNow()
            manager.awaitQueuedReconciliationForTesting()
            assertSame(runtimeA, manager.find(a.serverId))
            val b = f.insert(1)
            manager.reconcileNow()
            manager.awaitQueuedReconciliationForTesting()
            val runtimeB = manager.find(b.serverId)!!
            assertSame(runtimeA, manager.find(a.serverId))
            assertTrue(runtimeA.lanes().zip(actors).all { (lane, actor) -> lane.repository.isCurrent(actor) })
            val successor = Connection(a.normalizedBaseUrl, "replacement", "replacement-token")
            assertTrue(f.registry.replaceCredential(witness(a), successor) is RegistryMutationResult.Committed)
            // Deliberately force a read before manager reconciliation or asynchronous notification.
            assertNull(runtimeA.interactive.repository.readContext(Scope(), "shared-pane"))
            assertFalse(runtimeA.interactive.repository.isCurrent(actors[1]))
            assertSame(successor, runtimeA.interactive.connectionStore.captureServerCommitted().connection)
            manager.reconcileNow()
            manager.awaitQueuedReconciliationForTesting()
            val replacement = manager.find(a.serverId)!!
            assertNotSame(runtimeA, replacement)
            assertTrue(runtimeA.lanes().all { it.repository.disposalComplete })
            assertSame(runtimeB, manager.find(b.serverId))
            assertSame(successor, replacement.interactive.repository.readContext()!!.connection)
            val fresh = f.registry.find(a.serverId)!!
            assertTrue(f.registry.remove(witness(fresh)) is RegistryMutationResult.Committed)
            manager.reconcileNow()
            manager.awaitQueuedReconciliationForTesting()
            assertNull(manager.find(a.serverId))
            assertSame(runtimeB, manager.find(b.serverId))
            repeat(4) { manager.reconcileNow() }
            manager.awaitQueuedReconciliationForTesting()
            assertEquals(3, f.factory.ownedLaneCountForTesting)
            manager.close()
            assertEquals(0, f.factory.ownedLaneCountForTesting)
            assertEquals(0, f.registry.observerCount)
        }
    }

    @Test fun staleNotificationPayloadCannotRetireACommittedSuccessor() {
        Fixture().use { f ->
            val a = f.insert(0)
            val stale = f.registry.capture()
            val manager = ServerRuntimeManager(f.registry, f.factory)
            assertTrue(f.registry.replaceCredential(witness(a), Connection(a.normalizedBaseUrl, "next", "new-token")) is RegistryMutationResult.Committed)
            manager.reconcileNow()
            manager.awaitQueuedReconciliationForTesting()
            val fresh = manager.find(a.serverId)!!
            val committed = f.registry.find(a.serverId)!!
            assertSame(committed.activeConnection, fresh.interactive.repository.readContext()!!.connection)
            assertEquals(committed.credentialIncarnationId, fresh.owner.credentialIncarnation)
            f.registry.trigger(stale)
            manager.awaitQueuedReconciliationForTesting()
            assertSame(fresh, manager.find(a.serverId))
            assertFalse(fresh.interactive.repository.isDisposed)
            manager.close()
        }
    }

    @Test fun externallyDisposedDestinationStillClosesAllResourcesAndManagerClosesOtherDestinations() {
        Fixture().use { f ->
            val a = f.insert(0)
            val manager = ServerRuntimeManager(f.registry, f.factory)
            val first = manager.open(a)!!
            val second = manager.open(a)!!
            first.repository.dispose()
            assertTrue(first.repository.disposalComplete)
            assertEquals(LaneCleanupResult.Complete, manager.dispose(first))
            assertEquals(0, first.connectionStore.observerCountForTesting)
            assertEquals(4, f.factory.ownedLaneCountForTesting)
            manager.close()
            assertTrue(second.repository.disposalComplete)
            assertEquals(0, second.connectionStore.observerCountForTesting)
            assertEquals(0, f.factory.ownedLaneCountForTesting)
            assertEquals(0, f.registry.observerCount)
        }
    }

    @Test fun incompleteConstructionRetainsOriginalCallbacksAndProjectionUntilRetry() {
        var fail = true
        Fixture(onReadRetired = { _, _ -> check(!fail) { "held original cleanup" } }).use { f ->
            val a = f.insert(0)
            var partial: ServerRuntimeLane? = null
            f.factory.beforeLanePublicationForTesting = { lane -> partial = lane; error("construction failure") }
            assertThrows(IllegalStateException::class.java) { f.factory.openOwnedLane(a) }
            val lane = partial!!
            assertFalse(lane.repository.disposalComplete)
            assertEquals(1, f.registry.observerCount)
            assertEquals(1, f.factory.pendingCleanupCountForTesting)
            fail = false
            f.factory.beforeLanePublicationForTesting = {}
            assertTrue(f.factory.retryPendingDisposals())
            assertTrue(lane.repository.disposalComplete)
            assertEquals(0, lane.connectionStore.observerCountForTesting)
            assertEquals(0, f.factory.pendingCleanupCountForTesting)
            assertEquals(0, f.registry.observerCount)
        }
    }

    @Test fun destinationConstructionRacingManagerCloseCannotPublishAnOrphan() {
        Fixture().use { f ->
            val a = f.insert(0)
            val manager = ServerRuntimeManager(f.registry, f.factory)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.factory.beforeLanePublicationForTesting = { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
            val result = AtomicReference<com.lateapex.collie.ui.OwnedDestinationLane?>()
            val worker = Thread { result.set(manager.open(a)) }
            worker.start()
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            manager.close()
            release.countDown()
            worker.join(10_000)
            assertFalse(worker.isAlive)
            assertNull(result.get())
            assertEquals(0, f.factory.ownedLaneCountForTesting)
            assertEquals(0, f.registry.observerCount)
        }
    }

    @Test fun heldEncryptedPushCommitAfterClosureIsInertAndSiblingRemainsAdmitted() {
        Fixture().use { f ->
            val a = f.insert(0)
            val b = f.insert(1)
            val laneA = f.factory.openOwnedLane(a)!!
            val laneB = f.factory.openOwnedLane(b)!!
            val actorA = laneA.repository.readContext()!!
            val actorB = laneB.repository.readContext()!!
            val key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest((a.normalizedBaseUrl.value + "\u0000" + a.activeConnection!!.token).encodeToByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
            val enrollment = PushEnrollment("instance_a", a.normalizedBaseUrl.value, a.credentialIncarnationId!!, hash,
                registrationId = "registration_aaaaaaaa", signingPublicKey = encode(key.public.encoded))
            assertTrue(laneA.pushAccess.write(actorA, enrollment))
            val payload = buildJsonObject {
                put("schemaVersion", 1); put("registrationId", enrollment.registrationId); put("slot", "same-slot"); put("sequence", 1)
                put("expiresAt", System.currentTimeMillis() + 60_000); put("kind", "blocked"); put("title", "Needs you"); put("body", "Work")
                putJsonObject("target") { put("screen", "pane"); put("paneId", "p1") }
            }.toString()
            val signed = buildJsonObject {
                put("payload", payload); put("signature", Signature.getInstance("Ed25519").run { initSign(key.private); update(payload.encodeToByteArray()); encode(sign()) })
            }.toString().encodeToByteArray()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.pushCipher.beforeEncrypt = { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
            val result = AtomicReference<NativePushReceiverCustody.Accepted?>()
            val worker = Thread { result.set(laneA.pushAccess.accept(actorA, signed, true, enrollment.instance)) }
            worker.start()
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            // Close shared admission without running persistence callbacks under that coordinator.
            val work = f.admission.closeOwner(laneA.connectionStore,
                OwnerAdmissionWitness(a.serverId, a.activeConnection!!, a.credentialIncarnationId!!), OwnerAdmissionCloseReason.ACCESS_FROZEN)!!
            assertFalse(laneA.repository.isCurrent(actorA))
            assertTrue(laneB.repository.isCurrent(actorB))
            release.countDown()
            worker.join(10_000)
            assertFalse(worker.isAlive)
            assertNull(result.get())
            f.pushCipher.beforeEncrypt = {}
            assertEquals(1L, f.pushRegistry.read(NativePushOwner(a.serverId, a.credentialIncarnationId!!, a.normalizedBaseUrl.value, hash))!!.sequences["same-slot"])
            f.admission.deliver(work)
            assertTrue(laneB.repository.isCurrent(actorB))
        }
    }

    @Test fun temporaryOwnerClosureFencesEveryOriginalLaneButAdmitsFreshSameProcessActors() {
        val context = IsolatedAuthorityTestContext(ApplicationProvider.getApplicationContext<Context>())
        val custody = AgentAutomationCustody(context, TestCipher(), preferencesOverride =
            context.getSharedPreferences("runtime-agent-${UUID.randomUUID()}", Context.MODE_PRIVATE))
        Fixture(onReadRetired = { event, route -> check(custody.retire(event, route)) }).use { f ->
            val a = f.insert(0)
            val first = f.factory.openOwnedLane(a)!!
            val second = f.factory.openOwnedLane(a)!!
            first.repository.selectSubject(Scope(), "first-pane")
            second.repository.selectSubject(Scope(), "intermediate-pane")
            second.repository.selectSubject(Scope(), "second-pane")
            val actor1 = first.repository.readContext(Scope(), "first-pane")!!
            val actor2 = second.repository.readContext(Scope(), "second-pane")!!
            val route = actor1.savedServerCustodyRoute()!!
            assertEquals(route, actor2.savedServerCustodyRoute())
            assertNotEquals(actor1.navigationGeneration, actor2.navigationGeneration)
            assertTrue(custody.track(first.repository, actor1, route))
            assertTrue(custody.track(second.repository, actor2, route))
            fun record(actor: ScopedReadContext, id: String) = StoredAgentAction(id, actor.custodyVersion,
                null, null, actor.key.subjectIdentity!!, "terminal", "runtime", "a".repeat(64), "b".repeat(64), "prompt", "pending", route)
            first.repository.proxyIdentityChanged()
            assertFalse(custody.track(first.repository, actor1, route))
            assertFalse(custody.track(second.repository, actor2, route))
            assertFalse(custody.reserve(second.repository, actor2, record(actor2, "late-original-second")))
            val fresh = second.repository.readContext(Scope(), "second-pane")!!
            assertEquals(actor2.custodyProcessIdentity, fresh.custodyProcessIdentity)
            assertTrue(fresh.navigationGeneration > actor2.navigationGeneration)
            assertTrue(second.repository.isCurrent(fresh))
            assertTrue(custody.track(second.repository, fresh, route))
            assertTrue(custody.reserve(second.repository, fresh, record(fresh, "fresh-second")))
            assertEquals("pending", custody.get("fresh-second", route)!!.state)
        }
    }

    @Test fun twoHundredSixtyDistinctSavedDestinationRetirementsKeepAgentCustodyAvailableAndUnknownExact() {
        val context = IsolatedAuthorityTestContext(ApplicationProvider.getApplicationContext<Context>())
        val preferences = context.getSharedPreferences("runtime-agent-many-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val cipher = TestCipher()
        val custody = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
        var retired = 0
        Fixture(onReadRetired = { event, route ->
            check(custody.retire(event, route)); retired++
        }).use { f ->
            val a = f.insert(0)
            fun record(actor: ScopedReadContext, id: String) = StoredAgentAction(id, actor.custodyVersion,
                null, null, actor.key.subjectIdentity!!, "terminal", "runtime", "a".repeat(64), "b".repeat(64),
                "prompt", "pending", actor.savedServerCustodyRoute())
            val original = f.factory.openOwnedLane(a)!!
            val actor = original.repository.readContext(Scope(), "held-pane")!!
            val row = record(actor, "original-held-request")
            assertTrue(custody.reserve(original.repository, actor, row))
            assertTrue(f.factory.dispose(original))
            assertTrue(original.repository.disposalComplete)
            assertEquals("unknown", custody.get(row.id, row.savedServerRoute)!!.state)
            val quarantinedCiphertext = preferences.getString("sealed", null)
            val laneStamps = mutableSetOf<String?>()
            repeat(260) { index ->
                val lane = f.factory.openOwnedLane(a)!!
                val read = lane.repository.readContext(Scope(), "read-only-$index")!!
                assertTrue(laneStamps.add(read.custodyVersion.publicationLaneStamp))
                assertTrue("ordinary destination $index must finish cleanup", f.factory.dispose(lane))
                assertTrue(lane.repository.disposalComplete)
                assertFalse(custody.reserve(lane.repository, read, record(read, "late-$index")))
            }
            assertEquals(261, retired)
            assertEquals("zero-row retirement must not rewrite or grow the encrypted journal",
                quarantinedCiphertext, preferences.getString("sealed", null))
            val restored = AgentAutomationCustody(context, cipher, preferencesOverride = preferences)
            assertFalse(restored.reserve(original.repository, actor, record(actor, "late-original")))
            assertEquals(row.copy(state = "unknown"), restored.get(row.id, row.savedServerRoute))
            val freshLane = f.factory.openOwnedLane(a)!!
            val fresh = freshLane.repository.readContext(Scope(), "held-pane")!!
            val freshRecord = record(fresh, "fresh-deliberate-request")
            assertTrue(restored.track(freshLane.repository, fresh, fresh.savedServerCustodyRoute()))
            assertFalse("UNKNOWN prevents a new request ID on the original target", restored.reserve(freshLane.repository, fresh, freshRecord))
            assertFalse(restored.finish(original.repository, actor, row, "succeeded"))
            assertTrue(restored.finish(freshLane.repository, fresh, row, "abandoned"))
            val processDead = freshRecord.copy(owner = freshRecord.owner.copy(
                processIdentity = UUID.randomUUID().toString(), publicationLaneStamp = UUID.randomUUID().toString()))
            assertFalse("inert prior-process fields cannot borrow a live actor", restored.reserve(freshLane.repository, fresh, processDead))
            assertTrue(restored.reserve(freshLane.repository, fresh, freshRecord))
            val bLane = f.factory.openOwnedLane(f.insert(1))!!
            val b = bLane.repository.readContext(Scope(), "held-pane")!!
            assertTrue(restored.reserve(bLane.repository, b, record(b, "independent-B")))
            assertEquals("pending", restored.get("independent-B", b.savedServerCustodyRoute())!!.state)
            assertTrue(f.registry.replaceCredential(witness(a), Connection(a.normalizedBaseUrl,
                "successor", "successor-token")) is RegistryMutationResult.Committed)
            val successorLane = f.factory.openOwnedLane(f.registry.find(a.serverId)!!)!!
            val successor = successorLane.repository.readContext(Scope(), "held-pane")!!
            assertNotEquals(fresh.connectionIncarnation, successor.connectionIncarnation)
            assertFalse(restored.reserve(freshLane.repository, fresh, record(fresh, "late-before-replacement")))
            assertTrue(restored.reserve(successorLane.repository, successor, record(successor, "fresh-successor")))
            assertTrue(bLane.repository.isCurrent(b))
        }
    }

    @Test fun isolatedPairingThenSavedFactoryKeepsUnresolvedCustodyOnDisposal() {
        Fixture().use { f ->
            val endpoint = f.https.endpoints[0]
            val candidateApi = CollieApiClient(f.https.client.newBuilder().addInterceptor(NativeBootstrapInterceptor()).build(), Json)
            val markers = f.pairingMarkers()
            val service = IsolatedServerPairingService(f.registry, markers, OriginValidator(),
                PairingBootstrapTransport { origin, code, label -> candidateApi.pair(origin, code, label) },
                isReady = { true }, completeSelection = { PairingSelectionResult(PairingSelectionCompletion.NOT_REQUESTED) },
                verifySaved = { _, _ -> PairingVerificationResult.VERIFIED })
            val id = ServerId.random()
            val input = ServerPairingInput(ServerPairingMode.Add(id, "phone"), endpoint.baseUrl, "phone", "fixture-code")
            val prepared = (service.prepare(input, { true }, 1) as PairingPrepareResult.Ready).prepared
            assertTrue(f.registry.capture().records.isEmpty())
            endpoint.success("""{"token":"paired-fixture-token","label":"phone"}""")
            assertEquals(PairingNetworkResult.Paired, runBlocking { service.pair(prepared, input) { true } })
            val saved = service.commit(prepared) { true } as PairingSaveResult.Saved
            assertTrue(endpoint.takeRequest()!!.target.endsWith("/api/pair"))
            assertNull(endpoint.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS))
            val lane = f.factory.openOwnedLane(f.registry.find(saved.serverId)!!)!!
            val actor = lane.repository.readContext(Scope(), "same-pane")!!
            assertEquals(id, actor.committedServerId)
            assertEquals(saved.credentialIncarnation, actor.connectionIncarnation)
            val journal = DurableIntentJournal(f.context, TestCipher())
            val original = DurableIntentOwner.from(actor.connection, PaneAddress(Scope(), "same-pane"))
            val route = actor.savedServerCustodyRoute()!!
            val requestId = UUID.randomUUID().toString()
            val originalBody = buildJsonObject { put("requestId", requestId); put("turnId", "turn1"); put("text", "fixture original text") }.toString()
            assertTrue(journal.reserve(route, original, "send", requestId, originalBody))
            assertTrue(f.factory.dispose(lane))
            assertTrue(lane.repository.disposalComplete)
            val pending = journal.read(route, original) as DurableIntentJournal.Lookup.Pending
            assertEquals(requestId, pending.record.requestId)
            assertEquals(originalBody, pending.record.requestJson)
        }
    }

    @Test fun savedRepairUsesExactCasAndReportsPersistenceFailureWithoutReplay() {
        for (failPersistence in listOf(false, true)) Fixture().use { f ->
            val original = f.insert(0)
            val lane = f.factory.openOwnedLane(original)!!
            val actor = lane.repository.readContext()!!
            val api = CollieApiClient(f.https.client.newBuilder().addInterceptor(NativeBootstrapInterceptor()).build(), Json)
            val service = IsolatedServerPairingService(f.registry, f.pairingMarkers(), OriginValidator(),
                PairingBootstrapTransport { origin, code, label -> api.pair(origin, code, label) },
                isReady = { true }, completeSelection = { PairingSelectionResult(PairingSelectionCompletion.NOT_REQUESTED) },
                verifySaved = { _, _ -> PairingVerificationResult.VERIFIED })
            val input = ServerPairingInput(ServerPairingMode.Repair(original.serverId), original.normalizedBaseUrl.value, "phone", "fixture-code")
            val prepared = (service.prepare(input, { true }, 1, service.captureRepair(original.serverId)) as PairingPrepareResult.Ready).prepared
            if (failPersistence) f.failRegistryEncryption()
            val endpoint = f.https.endpoints[0]
            endpoint.success("""{"token":"new-pair-token","label":"phone"}""")
            assertEquals(PairingNetworkResult.Paired, runBlocking { service.pair(prepared, input) { lane.repository.isCurrent(actor) } })
            val result = service.commit(prepared) { lane.repository.isCurrent(actor) }
            assertTrue(endpoint.takeRequest()!!.target.endsWith("/api/pair"))
            assertNull("PAIR never replays after the received response", endpoint.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS))
            if (failPersistence) {
                assertTrue(result is PairingSaveResult.LocalSaveFailed)
                assertSame(original.connection, f.registry.find(original.serverId)!!.connection)
                assertTrue(lane.repository.isCurrent(actor))
            } else {
                assertTrue(result is PairingSaveResult.Saved)
                val current = f.registry.find(original.serverId)!!
                assertNotSame(original.connection, current.connection)
                assertNotEquals(original.credentialIncarnationId, current.credentialIncarnationId)
                assertNull(lane.repository.readContext())
                assertFalse(lane.repository.isCurrent(actor))
            }
            f.allowRegistryEncryption()
            f.factory.dispose(lane)
        }
    }

    @Test fun actualAppContainerSourceCannotBecomeARuntimeUntilExactSavedImportFinishes() {
        ExplicitSavedPairingFixture(explicitRepositoryTestApi()).use { f ->
            val graph = AppContainer(f.context, f.cipher)
            val source = graph.legacyMigrationSource
            val original = Connection(OriginValidator().requireValid("https://arbitrary.fixture/one/"), "phone", "original-token")
            source.save(original)
            assertTrue(graph.serverRegistry.capture().records.isEmpty())
            assertFalse(graph.serverOwnedEntryPointsEnabled)
            assertTrue(graph.initializeStartupMigration() is StartupMigrationState.Ready)
            val imported = graph.serverRegistry.capture().records.single()
            assertEquals(original, imported.connection)
            assertNull(source.captureCommitted()!!.connection)
            val lane = graph.serverRuntimeManager.open(imported)!!
            val actor = lane.repository.readContext()!!
            assertEquals(imported.serverId, actor.committedServerId)
            assertEquals(imported.credentialIncarnationId, actor.connectionIncarnation)
            source.save(Connection(OriginValidator().requireValid("https://another.fixture/two/"), "phone", "source-successor"))
            assertSame(imported.connection, lane.repository.readContext()!!.connection)
            assertEquals(listOf(imported.serverId), graph.serverRegistry.capture().records.map { it.serverId })
            graph.serverRuntimeManager.dispose(lane)
            graph.serverRuntimeManager.close()
        }
    }

    @Test fun activityDestinationRetainsExactSavedLaneAcrossConfigurationAndRefusesSuccessor() {
        ExplicitSavedPairingFixture(explicitRepositoryTestApi()).use { f ->
            val graph = AppContainer(f.context, f.cipher)
            assertTrue(graph.initializeStartupMigration() is StartupMigrationState.Ready)
            val original = f.insert(Connection(CollieOrigin("https://saved-destination.fixture/"), "phone", "original-token"))
            fun intent() = com.lateapex.collie.ui.ServerNavigationEnvelope(original.serverId,
                com.lateapex.collie.ui.NavigationTarget(com.lateapex.collie.ui.NavigationTargetKind.SERVER_HOME),
                original.credentialIncarnationId).putOn(android.content.Intent())
            val first = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java, intent()).setup()
            val second = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java, intent()).setup()
            try {
                val a = com.lateapex.collie.ui.ActivityServerDestination.retain(first.get(), graph)
                val b = com.lateapex.collie.ui.ActivityServerDestination.retain(second.get(), graph)
                assertTrue(a.available); assertTrue(b.available)
                assertNotSame(a.repository, b.repository)
                val actor = a.repository.readContext(Scope(), "pane-a")!!
                first.recreate()
                val retained = com.lateapex.collie.ui.ActivityServerDestination.retain(first.get(), graph)
                assertSame(a, retained); assertSame(a.repository, retained.repository)
                assertTrue(retained.repository.isCurrent(actor))
                assertTrue(graph.serverRegistry.replaceCredential(f.witness(original),
                    Connection(original.normalizedBaseUrl, "new phone", "successor-token")) is RegistryMutationResult.Committed)
                assertFalse(retained.available)
                assertNull(retained.repository.readContext())
                assertFalse(retained.repository.isCurrent(actor))
                assertFalse(b.available)
            } finally { first.pause().stop().destroy(); second.pause().stop().destroy(); graph.serverRuntimeManager.close() }
        }
    }

    @Test fun ownedDestinationExportsFactoryOwnedImagesAndCoordinator() {
        Fixture().use { f ->
            val record = f.insert(0)
            val manager = ServerRuntimeManager(f.registry, f.factory)
            val lane = manager.open(record)!!
            assertNotNull(lane.imageLoader)
            assertNotNull(lane.proxyCoordinator)
            assertTrue(lane.repository.readContext() != null)
            assertEquals(LaneCleanupResult.Complete, manager.dispose(lane))
            manager.close()
        }
    }

    @Test fun savedDestinationLanesKeepPrivateAuthorityIndependentAndReplacementRetiresOnlyOriginalServer() {
        Fixture().use { f ->
            val a = f.insert(0)
            val first = f.factory.openOwnedLane(a)!!
            val sibling = f.factory.openOwnedLane(a)!!
            val b = f.factory.openOwnedLane(f.insert(1))!!
            assertNotSame(first.repository, sibling.repository)
            val original = first.repository.readContext()!!
            val siblingActor = sibling.repository.readContext()!!
            val originalB = b.repository.readContext()!!
            first.repository.selectSubject(Scope(), "lane-local-subject")
            assertFalse(first.repository.isCurrent(original))
            assertTrue("A lane-local subject change preserves the sibling", sibling.repository.isCurrent(siblingActor))
            val beforeIdentity = first.repository.readContext()!!
            first.repository.proxyIdentityChanged()
            assertFalse(first.repository.isCurrent(beforeIdentity))
            assertFalse("Identity retirement covers every original lane of this saved owner", sibling.repository.isCurrent(siblingActor))
            val siblingAfterIdentity = sibling.repository.readContext()!!
            assertEquals(siblingActor.connectionIncarnation, siblingAfterIdentity.connectionIncarnation)
            assertTrue(sibling.repository.isCurrent(siblingAfterIdentity))
            assertFalse(runBlocking { first.repository.snapshot(Scope(), original) } is ApiResult.Success)
            assertEquals(0, f.https.endpoints[0].server.requestCount)
            val fresh = first.repository.readContext()!!
            first.repository.setLeadEpoch(42)
            assertFalse(first.repository.isCurrent(fresh))
            assertFalse("Lead retirement covers the original owner's sibling", sibling.repository.isCurrent(siblingAfterIdentity))
            val siblingAfterLead = sibling.repository.readContext()!!
            assertEquals(siblingActor.connectionIncarnation, siblingAfterLead.connectionIncarnation)
            assertTrue(sibling.repository.isCurrent(siblingAfterLead))
            assertTrue(b.repository.isCurrent(originalB))
            assertTrue(f.registry.replaceCredential(witness(a), Connection(a.normalizedBaseUrl, "successor", "new-token")) is RegistryMutationResult.Committed)
            assertNull(first.repository.readContext()); assertNull(sibling.repository.readContext())
            assertTrue(b.repository.isCurrent(originalB))
            assertTrue(f.factory.dispose(first))
            assertTrue(first.repository.disposalComplete)
            assertFalse(sibling.repository.isDisposed)
            assertTrue(f.factory.dispose(sibling))
            assertTrue(sibling.repository.disposalComplete)
            assertTrue(sibling.repository.disposalComplete)
        }
    }

    @Test fun filesSourceHandoffCreatesFreshExactOwnerActorAndRefusesSiblingOrRetiredOriginal() {
        Fixture().use { f ->
            val a = f.insert(0)
            val b = f.insert(1)
            val source = f.factory.openOwnedLane(a)!!
            val child = f.factory.openOwnedLane(a)!!
            val other = f.factory.openOwnedLane(b)!!
            val target = FilesTarget.Pane("pane:shared")
            val path = RelativeFilePath.parse("src/Main.kt")!!
            val original = source.repository.readContext(Scope(), target.id)!!
            val token = com.lateapex.collie.ui.FilesReadHandoff.issue(source.repository, target, Scope(), path, original)!!
            val admitted = com.lateapex.collie.ui.FilesReadHandoff.take(token, child.repository, target, Scope(), path.value)!!
            assertNotSame(original, admitted)
            assertSame(child.repository.laneId, admitted.laneId)
            assertTrue(child.repository.isCurrent(admitted))
            assertTrue(source.repository.isCurrent(original))
            assertNull(com.lateapex.collie.ui.FilesReadHandoff.take(token, child.repository, target, Scope(), path.value))
            val wrongOwner = com.lateapex.collie.ui.FilesReadHandoff.issue(source.repository, target, Scope(), path, original)!!
            assertNull(com.lateapex.collie.ui.FilesReadHandoff.take(wrongOwner, other.repository, target, Scope(), path.value))
            val retired = com.lateapex.collie.ui.FilesReadHandoff.issue(source.repository, target, Scope(), path, original)!!
            source.repository.selectSubject(Scope(), "replacement-pane")
            assertNull(com.lateapex.collie.ui.FilesReadHandoff.take(retired, child.repository, target, Scope(), path.value))
            assertEquals(0, f.https.endpoints.sumOf { it.server.requestCount })
        }
    }

    @Test fun authoritativePairingDenialNeverRunsManagerSiblingCleanupUnderOriginatingAdmissionLock() {
        val originLock = AtomicReference<Any?>()
        val callbackUnderOriginLock = java.util.concurrent.atomic.AtomicBoolean(false)
        val cleanupCount = java.util.concurrent.atomic.AtomicInteger()
        Fixture(onReadRetired = { _, _ ->
            cleanupCount.incrementAndGet()
            originLock.get()?.let { if (Thread.holdsLock(it)) callbackUnderOriginLock.set(true) }
        }).use { f ->
            val a = f.insert(0)
            val manager = ServerRuntimeManager(f.registrySource, f.factory)
            val runtime = manager.find(a.serverId)!!
            val source = runtime.interactive.repository
            val actor = source.readContext()!!
            originLock.set(CollieRepository::class.java.getDeclaredField("readAdmissionLock").apply { isAccessible = true }.get(source))
            f.https.endpoints[0].server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): mockwebserver3.MockResponse =
                    mockwebserver3.MockResponse.Builder().code(401)
                        .setHeader("X-Collie-Response-Source", "collie")
                        .setHeader("X-Collie-Native-Request-Id", request.headers["X-Collie-Native-Request-Id"] ?: "direct-fixture")
                        .setHeader("X-Collie-Error-Source", "collie")
                        .setHeader("X-Collie-Error-Factor", "pairing")
                        .setHeader("X-Collie-Error-Code", "pairing.expired")
                        .body("{\"error\":\"pairing expired\"}").build()
            }
            runBlocking { source.snapshot(Scope(), actor) }
            assertNull(f.registrySource.find(a.serverId)!!.activeConnection)
            assertFalse(source.isCurrent(actor))
            manager.reconcileNow() // Explicitly drain outside the originating admission lock.
            manager.awaitQueuedReconciliationForTesting()
            assertTrue(cleanupCount.get() > 0)
            assertFalse(callbackUnderOriginLock.get())
            manager.close()
        }
    }

    @Test fun failedManagerInitialCaptureClosesItsRegisteredObserver() {
        Fixture().use { f ->
            val failing = object : ServerRegistryStore by f.registry {
                override fun capture(): ServerRegistryCapture = error("initial capture unavailable")
            }
            assertThrows(IllegalStateException::class.java) { ServerRuntimeManager(failing, f.factory) }
            assertEquals(0, f.registry.observerCount)
        }
    }

    private fun witness(record: ServerRegistryRecord) = ServerConnectionWitness(record.serverId, record.credentialRevision, record.credentialIncarnationId, record.activeConnection)
    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private class TestCipher : SecretCipher {
        private val delegate = AgentFixtureCipher()
        @Volatile var beforeEncrypt: () -> Unit = {}
        override fun encrypt(plaintext: ByteArray): CipherEnvelope { beforeEncrypt(); return delegate.encrypt(plaintext) }
        override fun decrypt(envelope: CipherEnvelope): ByteArray = delegate.decrypt(envelope)
    }

    /** Observation payloads can be delayed independently of durable production registry commits. */
    private class TriggerRegistry(private val source: ServerRegistryStore) : ServerRegistryStore by source {
        private val observers = java.util.concurrent.CopyOnWriteArrayList<(ServerRegistryCapture) -> Unit>()
        val observerCount get() = observers.size
        override fun observe(observer: (ServerRegistryCapture) -> Unit): AutoCloseable {
            observers += observer
            observer(source.capture())
            return AutoCloseable { observers -= observer }
        }
        fun trigger(capture: ServerRegistryCapture) { observers.forEach { it(capture) } }
    }

    private class Fixture(onReadRetired: (AuthorityRetirement, SavedServerCustodyRoute) -> Unit = { _, _ -> }) : AutoCloseable {
        val context = IsolatedAuthorityTestContext(ApplicationProvider.getApplicationContext<Context>())
        val https = MultiEndpointHttpsFixture()
        private val crypto = ProxyHttpsFixture()
        private val cipher = TestCipher()
        val pushCipher = TestCipher()
        private val unique = UUID.randomUUID().toString()
        val registrySource = EncryptedServerRegistryStore(context, cipher, Json, OriginValidator(), context.getSharedPreferences("runtime-$unique", Context.MODE_PRIVATE))
        val registry = TriggerRegistry(registrySource)
        val admission = OwnerAdmissionCoordinator()
        val pushRegistry: NativePushRegistry
        val factory: ServerRuntimeFactory
        init {
            pushRegistry = NativePushRegistry(context, pushCipher)
            factory = ServerRuntimeFactory(context, Json { ignoreUnknownKeys = true }, OriginValidator(), registry,
                https.client, ProxyIdentityStore(context, cipher, Json, context.getSharedPreferences("proxy-$unique", Context.MODE_PRIVATE)),
                crypto.key, admission, ScopedImageBudget(), pushRegistry,
                LaunchIntentStore(context, cipher, Json, context.getSharedPreferences("launch-$unique", Context.MODE_PRIVATE)),
                EncryptedMachineRuleAttemptStore(context, cipher, Json, context.getSharedPreferences("machine-$unique", Context.MODE_PRIVATE)),
                OfflineContentStore(RetainedReadDatabase(context, cipher, directory = File(context.noBackupFilesDir, "runtime-retained-$unique"))),
                onReadRetired = onReadRetired)
        }
        fun pairingMarkers(): PairingAttemptMarkerStore {
            val markerContext = object : android.content.ContextWrapper(context) {
                override fun getApplicationContext(): Context = this
                override fun getNoBackupFilesDir() = File(context.noBackupFilesDir, "runtime-pairing-$unique").apply { mkdirs() }
            }
            return PairingAttemptMarkerStore(markerContext, TestCipher())
        }
        fun failRegistryEncryption() { cipher.beforeEncrypt = { error("Controlled registry persistence failure") } }
        fun allowRegistryEncryption() { cipher.beforeEncrypt = {} }
        fun insert(index: Int): ServerRegistryRecord {
            val endpoint = https.endpoints[index]
            val server = SavedServer(ServerId.random(), "server-$index", Connection(CollieOrigin(endpoint.baseUrl), "phone", endpoint.identity.token))
            check(registry.insert(server, UUID.randomUUID().toString()) is RegistryMutationResult.Committed)
            return registry.find(server.id)!!
        }
        override fun close() { factory.closeOwnedLanes(); https.close(); crypto.close(); File(context.noBackupFilesDir, "runtime-pairing-$unique").deleteRecursively() }
    }
}
