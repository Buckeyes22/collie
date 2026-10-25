package com.lateapex.collie.network

import com.lateapex.collie.auth.ProxyHttpsFixture
import com.lateapex.collie.auth.ProxySignInCoordinator
import com.lateapex.collie.data.AuthorityRetirement
import com.lateapex.collie.data.LaneOwner
import com.lateapex.collie.data.OwnerAdmissionCloseReason
import com.lateapex.collie.data.OwnerAdmissionCoordinator
import com.lateapex.collie.data.OwnerAdmissionWitness
import com.lateapex.collie.data.OwnerIndexedProxyIdentityStore
import com.lateapex.collie.data.ProxyRecord
import com.lateapex.collie.data.ProxyTokens
import com.lateapex.collie.data.RegistryServerConnectionStore
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.multiserver.ContractServerRegistry
import com.lateapex.collie.multiserver.DeterministicGate
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.custodyVersion
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import okio.buffer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OwnerBoundTransportTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun twoOwnerTransportsKeepProxyTokensEtagsCapabilitiesAndCancellationScoped() = runBlocking {
        ProxyHttpsFixture().use { proxyFixture ->
            MultiEndpointHttpsFixture().use { fixture ->
                val (endpointA, endpointB) = fixture.endpoints
                val registry = ContractServerRegistry()
                val idA = ServerId.random()
                val idB = ServerId.random()
                val incarnationA = "11111111-1111-4111-8111-111111111111"
                val incarnationB = "22222222-2222-4222-8222-222222222222"
                val connectionA = Connection(CollieOrigin(endpointA.baseUrl), "A", endpointA.identity.token)
                val connectionB = Connection(CollieOrigin(endpointB.baseUrl), "B", endpointB.identity.token)
                val savedA = SavedServer(idA, "A", connectionA)
                val savedB = SavedServer(idB, "B", connectionB)
                registry.insert(savedA, incarnationA)
                registry.insert(savedB, incarnationB)
                val projectionA = RegistryServerConnectionStore(registry, idA)
                val projectionB = RegistryServerConnectionStore(registry, idB)
                val admission = OwnerAdmissionCoordinator()
                val repositoryA1 = CollieRepository(CollieApiClient(fixture.client, json), projectionA, OriginValidator(), ownerAdmissionCoordinator = admission)
                val repositoryA2 = CollieRepository(CollieApiClient(fixture.client, json), projectionA, OriginValidator(), ownerAdmissionCoordinator = admission)
                val repositoryB = CollieRepository(CollieApiClient(fixture.client, json), projectionB, OriginValidator(), ownerAdmissionCoordinator = admission)
                try {
                    val actorA = requireNotNull(repositoryA1.readContext())
                    val actorA2 = requireNotNull(repositoryA2.readContext())
                    val actorB = requireNotNull(repositoryB.readContext())
                    assertEquals(actorA.key.connectionGeneration, actorA2.key.connectionGeneration)
                    assertEquals(actorA.navigationGeneration, actorA2.navigationGeneration)
                    assertTrue(actorA.laneId !== actorA2.laneId)
                    val ownerA = LaneOwner(idA, incarnationA)
                    val ownerB = LaneOwner(idB, incarnationB)

                    val indexed = OwnerIndexedProxyIdentityStore(proxyFixture.store)
                    val proxyTokens = mutableMapOf<String, String>()
                    fun seedProxy(actor: com.lateapex.collie.data.ScopedReadContext, endpoint: MultiEndpointHttpsFixture.Endpoint) {
                        val profile = JsonObject(proxyFixture.rawProfile.let(json::parseToJsonElement).jsonObject.toMutableMap().apply {
                            put("gatewayOrigin", JsonPrimitive(endpoint.server.url("/").toString()))
                        }).toString()
                        val lease = indexed.capture(actor).first
                        val accessToken = json.parseToJsonElement(
                            proxyFixture.tokens("nonce-${endpoint.identity.id}", subject = "operator-${endpoint.identity.id}"),
                        ).jsonObject.getValue("access_token").jsonPrimitive.content
                        proxyTokens[endpoint.identity.id] = accessToken
                        val record = ProxyRecord(
                            origin = actor.key.origin,
                            connectionIdentity = actor.key.pairedDeviceIdentity,
                            profile = profile,
                            tokens = ProxyTokens(
                                accessToken = accessToken,
                                refreshToken = "owner-refresh",
                                subject = "operator-${endpoint.identity.id}",
                                expiresAt = Long.MAX_VALUE,
                                thumbprint = proxyFixture.key.thumbprint,
                                nonce = "nonce-${endpoint.identity.id}",
                            ),
                            custody = actor.custodyVersion,
                        )
                        assertTrue(indexed.commit(lease, record))
                    }
                    seedProxy(actorA, endpointA)
                    seedProxy(actorB, endpointB)

                    val transportA = OwnerBoundTransport.create(
                        ownerA, connectionA, projectionA, repositoryA1::readContext,
                        { actor -> repositoryA1.isCurrent(actor) || repositoryA2.isCurrent(actor) },
                        fixture.client, json,
                    ) { binding ->
                        ProxySignInCoordinator(
                            proxyFixture.store,
                            proxyFixture.key,
                            binding::currentConnection,
                            binding::currentActor,
                            proxyFixture.client,
                            actorCurrent = binding::isCurrent,
                        )
                    }
                    val transportB = OwnerBoundTransport.create(
                        ownerB, connectionB, projectionB, repositoryB::readContext, repositoryB::isCurrent,
                        fixture.client, json,
                    ) { binding ->
                        ProxySignInCoordinator(
                            proxyFixture.store,
                            proxyFixture.key,
                            binding::currentConnection,
                            binding::currentActor,
                            proxyFixture.client,
                            actorCurrent = binding::isCurrent,
                        )
                    }
                    val laneRetirementsA1 = mutableListOf<AuthorityRetirement>()
                    val retireA1 = repositoryA1.onReadContextRetired { event ->
                        laneRetirementsA1 += event
                        transportA.retire(event)
                    }
                    val retireA2 = repositoryA2.onReadContextRetired(transportA::retire)
                    val retireB = repositoryB.onReadContextRetired(transportB::retire)

                    assertSame("derived transports retain the shared dispatcher", fixture.client.dispatcher, transportA.httpClient.dispatcher)
                    assertSame("derived transports retain the shared pool", fixture.client.connectionPool, transportA.httpClient.connectionPool)
                    assertSame("owner B also retains the shared dispatcher", fixture.client.dispatcher, transportB.httpClient.dispatcher)
                    assertSame("owner B also retains the shared pool", fixture.client.connectionPool, transportB.httpClient.connectionPool)

                    installApiDispatcher(endpointA, endpointA, endpointB)
                    installApiDispatcher(endpointB, endpointA, endpointB)
                    assertTrue("owner transport refuses an untagged request", transportA.api.health(connectionA) is ApiResult.Failure)
                    assertEquals(0, endpointA.server.requestCount)
                    val candidate = Connection(connectionA.origin, "bootstrap", null)
                    assertTrue("explicit tokenless bootstrap keeps its separate admission", transportA.api.health(candidate) is ApiResult.Success)
                    val bootstrap = requireNotNull(endpointA.takeRequest())
                    assertNull(bootstrap.headers["Authorization"])
                    assertNull(bootstrap.headers["Collie-Proxy-Authorization"])
                    assertNull(bootstrap.headers["DPoP"])
                    assertNull(bootstrap.headers["Cookie"])
                    val configA = RequestActorCustody.withActor(actorA) { transportA.api.config(connectionA) } as ApiResult.Success
                    val configB = RequestActorCustody.withActor(actorB) { transportB.api.config(connectionB) } as ApiResult.Success
                    assertTrue(configA.value.control!!.supportsNew("paneLayout"))
                    assertFalse(configA.value.control!!.supportsNew("guardedQueuedSend"))
                    assertTrue(configB.value.control!!.supportsNew("guardedQueuedSend"))
                    assertFalse(configB.value.control!!.supportsNew("paneLayout"))

                    val pane = PaneAddress(paneId = endpointA.identity.paneId)
                    val firstA = RequestActorCustody.withActor(actorA) {
                        transportA.api.pane(connectionA, pane)
                    } as ApiResult.Success
                    assertEquals("etag-a", firstA.etag)
                    assertEquals(endpointA.identity.marker, firstA.value.text)
                    assertTrue(RequestActorCustody.withActor(actorA) {
                        transportA.api.pane(connectionA, pane, etag = firstA.etag)
                    } is ApiResult.NotModified)
                    val paneB = PaneAddress(paneId = endpointB.identity.paneId)
                    val firstB = RequestActorCustody.withActor(actorB) {
                        transportB.api.pane(connectionB, paneB)
                    } as ApiResult.Success
                    assertEquals("etag-b", firstB.etag)
                    assertEquals(endpointB.identity.marker, firstB.value.text)

                    val recordedA = (1..4).map { requireNotNull(endpointA.takeRequest()) }
                    val recordedB = (1..3).map { requireNotNull(endpointB.takeRequest()) }
                    assertTrue(recordedA.any { it.target.endsWith("/api/config") && it.headers["Authorization"] == "Bearer ${endpointA.identity.token}" })
                    assertTrue(recordedB.any { it.target.endsWith("/api/config") && it.headers["Authorization"] == "Bearer ${endpointB.identity.token}" })
                    assertTrue(recordedA.all { it.target.startsWith("/alpha/collie/api/") })
                    assertTrue(recordedB.all { it.target.startsWith("/beta/collie/api/") })
                    assertTrue(recordedA.filter { it.headers["DPoP"] != null }.all { it.headers["Collie-Proxy-Authorization"]?.startsWith("DPoP ") == true })
                    assertTrue(recordedB.filter { it.headers["DPoP"] != null }.all { it.headers["Collie-Proxy-Authorization"]?.startsWith("DPoP ") == true })
                    assertTrue(recordedA.filter { it.headers["DPoP"] != null }.all {
                        it.headers["Collie-Proxy-Authorization"] == "DPoP ${proxyTokens.getValue("server-a")}"
                    })
                    assertTrue(recordedB.filter { it.headers["DPoP"] != null }.all {
                        it.headers["Collie-Proxy-Authorization"] == "DPoP ${proxyTokens.getValue("server-b")}"
                    })
                    val conditionalA = recordedA.single { it.target.contains("/api/pane/") && it.headers["If-None-Match"] != null }
                    val unconditionalB = recordedB.single { it.target.contains("/api/pane/") }
                    assertEquals("etag-a", conditionalA.headers["If-None-Match"])
                    assertNull(unconditionalB.headers["If-None-Match"])
                    assertTrue(recordedA.none { it.headers["Authorization"] == "Bearer ${endpointB.identity.token}" })
                    assertTrue(recordedB.none { it.headers["Authorization"] == "Bearer ${endpointA.identity.token}" })

                    val gateA = DeterministicGate()
                    val gateB = DeterministicGate()
                    holdHealthResponses(endpointA, gateA)
                    holdHealthResponses(endpointB, gateB)
                    val heldA = async(Dispatchers.Default) { RequestActorCustody.withActor(actorA) { transportA.api.health(connectionA) } }
                    val heldA2 = async(Dispatchers.Default) { RequestActorCustody.withActor(actorA2) { transportA.api.health(connectionA) } }
                    val heldB = async(Dispatchers.Default) { RequestActorCustody.withActor(actorB) { transportB.api.health(connectionB) } }
                    assertTrue(gateA.awaitEntered())
                    assertTrue(gateB.awaitEntered())
                    requireNotNull(endpointA.takeRequest())
                    requireNotNull(endpointA.takeRequest())
                    requireNotNull(endpointB.takeRequest())

                    repositoryA1.selectScope(Scope(host = "lane-a1-only"))
                    val retirementA = laneRetirementsA1.single()
                    assertTrue(retirementA.affects(actorA))
                    assertFalse(retirementA.affects(actorA2))
                    val cancelledA = heldA.await()
                    assertTrue(cancelledA is ApiResult.Failure)
                    assertFalse("A1 retirement leaves sibling A2 alive", heldA2.isCompleted)
                    assertFalse("A1 retirement leaves B's held response alive", heldB.isCompleted)
                    gateA.release()
                    gateB.release()
                    assertTrue("A2's held response completes", heldA2.await() is ApiResult.Success)
                    assertTrue("B's held response completes on the shared client", heldB.await() is ApiResult.Success)

                    endpointB.server.dispatcher = mockwebserver3.QueueDispatcher()
                    endpointB.success(endpointB.healthResponse())
                    assertTrue("shared transport remains usable after A cancellation", RequestActorCustody.withActor(actorB) {
                        transportB.api.health(connectionB)
                    } is ApiResult.Success)
                    val gateOwnerA = DeterministicGate()
                    val gateOwnerB = DeterministicGate()
                    holdHealthResponses(endpointA, gateOwnerA)
                    holdHealthResponses(endpointB, gateOwnerB)
                    val currentA1 = requireNotNull(repositoryA1.readContext())
                    val currentA2 = requireNotNull(repositoryA2.readContext())
                    val ownerHeldA1 = async(Dispatchers.Default) { RequestActorCustody.withActor(currentA1) { transportA.api.health(connectionA) } }
                    val ownerHeldA2 = async(Dispatchers.Default) { RequestActorCustody.withActor(currentA2) { transportA.api.health(connectionA) } }
                    val ownerHeldB = async(Dispatchers.Default) { RequestActorCustody.withActor(actorB) { transportB.api.health(connectionB) } }
                    assertTrue(gateOwnerA.awaitEntered())
                    assertTrue(gateOwnerB.awaitEntered())
                    requireNotNull(endpointA.takeRequest())
                    requireNotNull(endpointA.takeRequest())
                    requireNotNull(endpointB.takeRequest())
                    val witness = OwnerAdmissionWitness(idA, connectionA, incarnationA)
                    val committedA = projectionA.captureServerCommitted()
                    assertTrue(registry.remove(committedA) is com.lateapex.collie.data.RegistryMutationResult.Committed)
                    val close = requireNotNull(admission.closeRetiredOwner(witness, OwnerAdmissionCloseReason.REMOVED))
                    admission.deliver(close)
                    assertTrue("owner retirement cancels every A lane", ownerHeldA1.await() is ApiResult.Failure)
                    assertTrue("owner retirement cancels sibling A lane", ownerHeldA2.await() is ApiResult.Failure)
                    assertFalse("owner retirement leaves B's response alive", ownerHeldB.isCompleted)
                    gateOwnerA.release()
                    gateOwnerB.release()
                    assertTrue(ownerHeldB.await() is ApiResult.Success)
                    val beforeRefusal = endpointA.server.requestCount
                    assertTrue("closed owner admission rejects a new A actor", RequestActorCustody.withActor(currentA2) {
                        transportA.api.health(connectionA)
                    } is ApiResult.Failure)
                    assertEquals(beforeRefusal, endpointA.server.requestCount)
                    retireA1.close()
                    retireA2.close()
                    retireB.close()
                } finally {
                    repositoryA1.close()
                    repositoryA2.close()
                    repositoryB.close()
                    projectionA.close()
                    projectionB.close()
                }
            }
        }
    }

    @Test
    fun retirementCancelsAStalledBodyAndRejectsDecodedMutationWithoutReplaying() = runBlocking {
        ProxyHttpsFixture().use { proxyFixture ->
            MultiEndpointHttpsFixture().use { fixture ->
                val (endpointA, endpointB) = fixture.endpoints
                val registry = ContractServerRegistry()
                val idA = ServerId.random()
                val idB = ServerId.random()
                val incarnationA = "11111111-1111-4111-8111-111111111111"
                val incarnationB = "22222222-2222-4222-8222-222222222222"
                val connectionA = Connection(CollieOrigin(endpointA.baseUrl), "A", endpointA.identity.token)
                val connectionB = Connection(CollieOrigin(endpointB.baseUrl), "B", endpointB.identity.token)
                registry.insert(SavedServer(idA, "A", connectionA), incarnationA)
                registry.insert(SavedServer(idB, "B", connectionB), incarnationB)
                val projectionA = RegistryServerConnectionStore(registry, idA)
                val projectionB = RegistryServerConnectionStore(registry, idB)
                val admission = OwnerAdmissionCoordinator()
                val repositoryA = CollieRepository(CollieApiClient(fixture.client, json), projectionA, OriginValidator(), ownerAdmissionCoordinator = admission)
                val repositoryB = CollieRepository(CollieApiClient(fixture.client, json), projectionB, OriginValidator(), ownerAdmissionCoordinator = admission)
                val actorA = requireNotNull(repositoryA.readContext())
                val actorB = requireNotNull(repositoryB.readContext())
                val readingA = java.util.concurrent.CountDownLatch(1)
                val closedA = java.util.concurrent.CountDownLatch(1)
                val bodyB = DeterministicGate()
                val holdB = java.util.concurrent.atomic.AtomicBoolean(true)
                val retireAfterBytes = java.util.concurrent.atomic.AtomicBoolean(false)
                val shared = fixture.client.newBuilder().addInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    val original = response.body!!
                    val isA = chain.request().url.port == endpointA.server.port
                    val source = object : okio.ForwardingSource(original.source()) {
                        override fun read(sink: okio.Buffer, byteCount: Long): Long {
                            if (isA) readingA.countDown()
                            else if (holdB.compareAndSet(true, false)) bodyB.enterAndWait(10, java.util.concurrent.TimeUnit.SECONDS)
                            return super.read(sink, byteCount)
                        }

                        override fun close() {
                            try { super.close() } finally {
                                if (isA) closedA.countDown()
                                else if (retireAfterBytes.compareAndSet(true, false)) {
                                    // ResponseBody.string() has accepted all bytes, but the API
                                    // has not decoded/published its result yet.
                                    repositoryB.selectScope(Scope(host = "after-body-read"))
                                }
                            }
                        }
                    }.buffer()
                    response.newBuilder().body(object : okhttp3.ResponseBody() {
                        override fun contentType() = original.contentType()
                        override fun contentLength() = original.contentLength()
                        override fun source() = source
                    }).build()
                }.build()
                fun transport(owner: LaneOwner, connection: Connection,
                    projection: com.lateapex.collie.data.ServerConnectionStore, repository: CollieRepository) =
                    OwnerBoundTransport.create(owner, connection, projection, repository::readContext,
                        repository::isCurrent, shared, json) { binding ->
                        ProxySignInCoordinator(proxyFixture.store, proxyFixture.key,
                            binding::currentConnection, binding::currentActor, proxyFixture.client,
                            actorCurrent = binding::isCurrent)
                    }
                val transportA = transport(LaneOwner(idA, incarnationA), connectionA, projectionA, repositoryA)
                val transportB = transport(LaneOwner(idB, incarnationB), connectionB, projectionB, repositoryB)
                val retireA = repositoryA.onReadContextRetired(transportA::retire)
                val retireB = repositoryB.onReadContextRetired(transportB::retire)
                endpointA.server.enqueue(MockResponse.Builder().body(endpointA.healthResponse())
                    .bodyDelay(10, java.util.concurrent.TimeUnit.SECONDS).build())
                endpointB.success(endpointB.healthResponse())
                val heldA = async(Dispatchers.Default) { RequestActorCustody.withActor(actorA) { transportA.api.health(connectionA) } }
                val heldB = async(Dispatchers.Default) { RequestActorCustody.withActor(actorB) { transportB.api.health(connectionB) } }
                try {
                    assertTrue("A body consumption started after headers", readingA.await(3, java.util.concurrent.TimeUnit.SECONDS))
                    assertTrue("B body consumption started after headers", bodyB.awaitEntered(3, java.util.concurrent.TimeUnit.SECONDS))
                    assertTrue(registry.remove(projectionA.captureServerCommitted()) is com.lateapex.collie.data.RegistryMutationResult.Committed)
                    admission.deliver(requireNotNull(admission.closeRetiredOwner(
                        OwnerAdmissionWitness(idA, connectionA, incarnationA), OwnerAdmissionCloseReason.REMOVED)))
                    assertTrue("retirement closes A's socket while its body is stalled", withTimeout(3_000) { heldA.await() } is ApiResult.Failure)
                    assertTrue(closedA.await(3, java.util.concurrent.TimeUnit.SECONDS))
                    assertFalse("A retirement leaves B's body alive", heldB.isCompleted)
                    bodyB.release()
                    assertTrue(withTimeout(3_000) { heldB.await() } is ApiResult.Success)
                    assertEquals(1, endpointA.server.requestCount)
                    assertEquals(1, endpointB.server.requestCount)

                    // Retire after complete body consumption. The post-decode owner check must
                    // retain the one dispatched mutation as uncertain, without another POST.
                    retireAfterBytes.set(true)
                    endpointB.success("{\"ok\":true}")
                    val late = RequestActorCustody.withActor(actorB) {
                        transportB.api.keys(connectionB, PaneAddress(paneId = endpointB.identity.paneId), listOf("Enter"), null)
                    }
                    assertTrue(late is ApiResult.Failure)
                    assertTrue((late as ApiResult.Failure).error is ApiFailure.Network)
                    assertTrue(late.error.mutationOutcomeUnknown())
                    assertEquals("one read and exactly one dispatched mutation", 2, endpointB.server.requestCount)
                    val requestsB = listOf(requireNotNull(endpointB.takeRequest()), requireNotNull(endpointB.takeRequest()))
                    assertEquals(1, requestsB.count { it.method == "POST" && it.url?.pathSegments?.takeLast(3) == listOf("pane", endpointB.identity.paneId, "keys") })

                    endpointB.success(endpointB.healthResponse())
                    val freshB = requireNotNull(repositoryB.readContext())
                    assertTrue(RequestActorCustody.withActor(freshB) { transportB.api.health(connectionB) } is ApiResult.Success)
                    assertSame(shared.dispatcher, transportB.httpClient.dispatcher)
                    assertSame(shared.connectionPool, transportB.httpClient.connectionPool)
                } finally {
                    bodyB.release()
                    heldA.cancel()
                    heldB.cancel()
                    retireA.close()
                    retireB.close()
                    repositoryA.close()
                    repositoryB.close()
                    projectionA.close()
                    projectionB.close()
                }
            }
        }
    }

    @Test
    fun finalNetworkAdmissionRejectsTaggedMutationAfterSharedFenceClosesWithoutFanout() = runBlocking {
        ProxyHttpsFixture().use { proxyFixture ->
            MultiEndpointHttpsFixture().use { fixture ->
                val (endpointA, endpointB) = fixture.endpoints
                val registry = ContractServerRegistry()
                val idA = ServerId.random()
                val idB = ServerId.random()
                val incarnationA = "11111111-1111-4111-8111-111111111111"
                val incarnationB = "22222222-2222-4222-8222-222222222222"
                val connectionA = Connection(CollieOrigin(endpointA.baseUrl), "A", endpointA.identity.token)
                val connectionB = Connection(CollieOrigin(endpointB.baseUrl), "B", endpointB.identity.token)
                registry.insert(SavedServer(idA, "A", connectionA), incarnationA)
                registry.insert(SavedServer(idB, "B", connectionB), incarnationB)
                val projectionA = RegistryServerConnectionStore(registry, idA)
                val projectionB = RegistryServerConnectionStore(registry, idB)
                val admission = OwnerAdmissionCoordinator()
                val repositoryA = CollieRepository(CollieApiClient(fixture.client, json), projectionA, OriginValidator(), ownerAdmissionCoordinator = admission)
                val repositoryB = CollieRepository(CollieApiClient(fixture.client, json), projectionB, OriginValidator(), ownerAdmissionCoordinator = admission)
                val actorA = requireNotNull(repositoryA.readContext())
                val actorB = requireNotNull(repositoryB.readContext())
                val beforeFinalAdmission = DeterministicGate()
                val shared = fixture.client.newBuilder().addNetworkInterceptor { chain ->
                    // Inherited interceptors precede CollieApiClient's final dispatch check.
                    // The owner app interceptor and TLS setup have already completed here.
                    if (chain.request().url.port == endpointA.server.port) beforeFinalAdmission.enterAndWait(10, java.util.concurrent.TimeUnit.SECONDS)
                    chain.proceed(chain.request())
                }.build()
                fun transport(owner: LaneOwner, connection: Connection,
                    projection: com.lateapex.collie.data.ServerConnectionStore, repository: CollieRepository) =
                    OwnerBoundTransport.create(owner, connection, projection, repository::readContext,
                        repository::isCurrent, shared, json) { binding ->
                        ProxySignInCoordinator(proxyFixture.store, proxyFixture.key,
                            binding::currentConnection, binding::currentActor, proxyFixture.client,
                            actorCurrent = binding::isCurrent)
                    }
                val transportA = transport(LaneOwner(idA, incarnationA), connectionA, projectionA, repositoryA)
                val transportB = transport(LaneOwner(idB, incarnationB), connectionB, projectionB, repositoryB)
                val deliveriesA = java.util.concurrent.atomic.AtomicInteger()
                val observationA = repositoryA.onReadContextRetired { event ->
                    deliveriesA.incrementAndGet()
                    transportA.retire(event)
                }
                endpointA.success("{\"ok\":true}")
                endpointB.success(endpointB.healthResponse())
                var closure: com.lateapex.collie.data.OwnerAdmissionCloseWork? = null
                val pending = async(Dispatchers.Default) {
                    assertNull("direct tagged API has no OriginalReadActor wrapper", kotlin.coroutines.coroutineContext[com.lateapex.collie.data.OriginalReadActor])
                    RequestActorCustody.withActor(actorA) {
                        transportA.api.keys(connectionA, PaneAddress(paneId = endpointA.identity.paneId), listOf("Enter"), null)
                    }
                }
                try {
                    assertTrue(beforeFinalAdmission.awaitEntered(3, java.util.concurrent.TimeUnit.SECONDS))
                    closure = requireNotNull(admission.closeOwner(projectionA,
                        OwnerAdmissionWitness(idA, connectionA, incarnationA), OwnerAdmissionCloseReason.ACCESS_FROZEN))
                    assertFalse(repositoryA.isCurrent(actorA))
                    assertEquals("shared fence closes before retirement fanout", 0, deliveriesA.get())
                    assertTrue("unrelated B remains admitted", repositoryB.isCurrent(actorB))
                    assertTrue(RequestActorCustody.withActor(actorB) { transportB.api.health(connectionB) } is ApiResult.Success)
                    beforeFinalAdmission.release()
                    val refused = withTimeout(3_000) { pending.await() }
                    assertTrue(refused is ApiResult.Failure)
                    assertTrue((refused as ApiResult.Failure).error is ApiFailure.Network)
                    assertEquals("no A mutation reaches the server after closure", 0, endpointA.server.requestCount)
                    assertEquals("B performs its own request", 1, endpointB.server.requestCount)
                    assertEquals("refusal did not depend on callback cancellation", 0, deliveriesA.get())
                } finally {
                    beforeFinalAdmission.release()
                    pending.cancel()
                    closure?.let(admission::deliver)
                    observationA.close()
                    repositoryA.close()
                    repositoryB.close()
                    projectionA.close()
                    projectionB.close()
                }
            }
        }
    }

    private fun installApiDispatcher(
        endpoint: MultiEndpointHttpsFixture.Endpoint,
        endpointA: MultiEndpointHttpsFixture.Endpoint,
        endpointB: MultiEndpointHttpsFixture.Endpoint,
    ) {
        endpoint.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.target.endsWith("/api/health") -> MockResponse.Builder()
                    .setHeader("DPoP-Nonce", "nonce-${endpoint.identity.id}")
                    .body(endpoint.healthResponse())
                    .build()
                request.target.endsWith("/api/config") -> MockResponse.Builder()
                    .setHeader("Content-Type", "application/json")
                    .body(endpoint.configResponse())
                    .build()
                request.target.contains("/api/pane/") -> {
                    val etag = if (endpoint === endpointA) "etag-a" else if (endpoint === endpointB) "etag-b" else "etag"
                    if (request.headers["If-None-Match"] == etag) {
                        MockResponse.Builder().code(304).setHeader("ETag", etag).build()
                    } else {
                        MockResponse.Builder().setHeader("Content-Type", "application/json")
                            .setHeader("ETag", etag)
                            .body("""{"paneId":"${endpoint.identity.paneId}","text":"${endpoint.identity.marker}","truncated":false,"revision":1}""")
                            .build()
                    }
                }
                else -> MockResponse.Builder().code(404).body("{}").build()
            }
        }
    }

    private fun holdHealthResponses(endpoint: MultiEndpointHttpsFixture.Endpoint, gate: DeterministicGate) {
        endpoint.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                gate.enterAndWait()
                return MockResponse.Builder()
                    .setHeader("DPoP-Nonce", "nonce-${endpoint.identity.id}")
                    .body(endpoint.healthResponse())
                    .build()
            }
        }
    }
}
