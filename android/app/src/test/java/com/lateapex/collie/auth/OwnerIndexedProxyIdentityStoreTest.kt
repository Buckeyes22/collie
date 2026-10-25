package com.lateapex.collie.auth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.ServerId
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OwnerIndexedProxyIdentityStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val preferences = context.getSharedPreferences("proxy_owner_index_test", Context.MODE_PRIVATE)
    private val cipher = object : SecretCipher {
        override fun encrypt(plaintext: ByteArray) = CipherEnvelope(byteArrayOf(1), plaintext.map { (it.toInt() xor 90).toByte() }.toByteArray())
        override fun decrypt(envelope: CipherEnvelope) = envelope.ciphertext.map { (it.toInt() xor 90).toByte() }.toByteArray()
    }
    private val profile = """{"schema":1,"issuer":"https://issuer.example/","clientId":"native","audience":"gateway","redirectUri":"com.lateapex.collie:/oauth2redirect","authorizationEndpoint":"https://issuer.example/authorize","tokenEndpoint":"https://issuer.example/token","jwksEndpoint":"https://issuer.example/jwks","gatewayOrigin":"https://gateway.example/","algorithms":["ES256"],"jwks":[{"kty":"EC","crv":"P-256","x":"${ProxyJose.encode(ByteArray(32) { 1 })}","y":"${ProxyJose.encode(ByteArray(32) { 2 })}","kid":"issuer"}]}"""

    private fun actor(serverId: ServerId, incarnation: String, connection: Connection, lane: LaneId, generation: Long = 1) =
        ScopedReadContext(
            ScopedRequestKey(connection.origin.value, generation, "d".repeat(64), 0, null, null, null, lane),
            connection,
            1,
            connectionIncarnation = incarnation,
            committedStore = true,
            committedSnapshot = CommittedConnectionSnapshot(4, incarnation, connection),
            laneId = lane,
            committedServerId = serverId,
        )

    private fun record(actor: ScopedReadContext, state: String? = null): ProxyRecord = ProxyRecord(
        origin = actor.key.origin,
        connectionIdentity = actor.key.pairedDeviceIdentity,
        profile = profile,
        tokens = ProxyTokens("access-${actor.key.origin}", "refresh", "operator", Long.MAX_VALUE, "thumbprint", "nonce",
            "abcdefghijklmnop", 7),
        transaction = state?.let { ProxyTransaction(it, "nonce", "verifier", 60_001L,
            actor.key.pairedDeviceIdentity, actor.key.connectionGeneration, "process", actor.custodyVersion) },
        binding = ProxyBindingWitness("https://issuer.example/", "operator", "thumbprint", "abcdefghijklmnop", 7),
        custody = actor.custodyVersion,
    )

    @Test fun twoOwnersAndSiblingLanesSurviveRestartAndExactRetirementAck() {
        preferences.edit().clear().commit()
        val store = ProxyIdentityStore(context, cipher, Json, preferences)
        val indexed = OwnerIndexedProxyIdentityStore(store)
        val idA = ServerId.random(); val idB = ServerId.random()
        val incA = "11111111-1111-4111-8111-111111111111"
        val incB = "22222222-2222-4222-8222-222222222222"
        val connectionA = Connection(CollieOrigin("https://gateway.example/a/"), "phone", "pair-a")
        val connectionB = Connection(CollieOrigin("https://gateway.example/b/"), "phone", "pair-b")
        val laneA = LaneId.create(); val laneASibling = LaneId.create(); val laneB = LaneId.create()
        val a = actor(idA, incA, connectionA, laneA)
        val aSibling = actor(idA, incA, connectionA, laneASibling)
        val b = actor(idB, incB, connectionB, laneB)

        val leaseA = indexed.capture(a).first
        assertTrue(indexed.commit(leaseA, record(a, "callback-a")))
        val leaseB = indexed.capture(b).first
        assertTrue(indexed.commit(leaseB, record(b, "callback-b")))
        val aLaneLease = indexed.capture(aSibling).first
        assertTrue(indexed.current(aLaneLease))
        assertEquals("callback-a", indexed.record(a)!!.transaction!!.state)
        assertEquals("callback-b", indexed.record(b)!!.transaction!!.state)

        // The browser stopping retires the live presentation lease, not its one-shot transaction.
        assertNull(indexed.consume("callback-a", aSibling.key.pairedDeviceIdentity,
            aSibling.key.connectionGeneration, "process", 1, aSibling.custodyVersion, aSibling))
        assertEquals("callback-a", indexed.record(a)!!.transaction!!.state)
        store.suspendPresentation(a)
        assertFalse(store.current(leaseA))
        assertEquals("callback-a", indexed.consume("callback-a", a.key.pairedDeviceIdentity,
            a.key.connectionGeneration, "process", 1, a.custodyVersion, a)!!.second.state)
        assertNull(indexed.consume("callback-a", a.key.pairedDeviceIdentity,
            a.key.connectionGeneration, "process", 1, a.custodyVersion, a))
        assertEquals("callback-b", indexed.record(b)!!.transaction!!.state)

        // The pending original binding is committed atomically with owner removal and survives restart.
        val removal = AuthorityRetirement(AuthorityInvalidation.DISCONNECTED, a.custodyOwner, true,
            a.connection, incA, a.key.connectionGeneration, a.navigationGeneration, laneId = a.laneId)
        assertTrue(store.retireOwned(removal, removeRecord = true))
        val pending = store.pendingRetirements()
        val exactA = assertNotNullAndReturn(pending.single())
        assertEquals(idA.value, exactA.serverId)
        assertEquals(incA, exactA.credentialIncarnation)

        val restarted = ProxyIdentityStore(context, cipher, Json, preferences)
        val restartedIndexed = OwnerIndexedProxyIdentityStore(restarted)
        assertNull(restartedIndexed.record(a))
        assertEquals("callback-b", restartedIndexed.record(b)!!.transaction!!.state)
        assertEquals(listOf(exactA), restarted.pendingRetirements())
        val lifecycle = ProxyBindingLifecycle(restarted)
        val legacyEvents = mutableListOf<ProxyBindingRetirement>()
        val ownerEvents = mutableListOf<ProxyBindingRetirement>()
        lifecycle.observe(legacyEvents::add)
        lifecycle.observeOwner(idA.value, incA, ownerEvents::add)
        assertTrue(legacyEvents.isEmpty())
        assertEquals(listOf(exactA), ownerEvents)
        restarted.acknowledgeRetirement(exactA.copy(revision = exactA.revision + 1))
        assertEquals(listOf(exactA), restarted.pendingRetirements())
        restarted.acknowledgeRetirement(exactA.copy(credentialIncarnation = incB))
        assertEquals(listOf(exactA), restarted.pendingRetirements())
        restarted.acknowledgeRetirement(exactA)
        assertTrue(restarted.pendingRetirements().isEmpty())
        assertEquals("callback-b", restartedIndexed.record(b)!!.transaction!!.state)
    }

    @Test fun missingIncarnationCannotEnterOwnerIndexAndSuccessorCannotBeRetiredByOldWitness() {
        preferences.edit().clear().commit()
        val store = ProxyIdentityStore(context, cipher, Json, preferences)
        val id = ServerId.random()
        val connection = Connection(CollieOrigin("https://gateway.example/a/"), "phone", "pair-a")
        val missing = actor(id, "", connection, LaneId.create()).copyMissingIncarnationForTest()
        assertThrows(IllegalStateException::class.java) { OwnerIndexedProxyIdentityStore(store).capture(missing) }

        val old = actor(id, "33333333-3333-4333-8333-333333333333", connection, LaneId.create())
        val next = actor(id, "44444444-4444-4444-8444-444444444444", connection, LaneId.create())
        val indexed = OwnerIndexedProxyIdentityStore(store)
        assertTrue(indexed.commit(indexed.capture(old).first, record(old)))
        assertTrue(indexed.commit(indexed.capture(next).first, record(next)))
        val oldRetirement = AuthorityRetirement(AuthorityInvalidation.DISCONNECTED, old.custodyOwner, true,
            old.connection, old.connectionIncarnation, old.key.connectionGeneration, old.navigationGeneration, laneId = old.laneId)
        assertTrue(store.retireOwned(oldRetirement, removeRecord = true))
        assertNull(indexed.record(old))
        assertEquals("access-${next.key.origin}", indexed.record(next)!!.tokens!!.accessToken)
    }

    @Test fun ownerOutboxCapacityRefusesTheNextCommitWithoutDroppingExistingRows() {
        preferences.edit().clear().commit()
        val store = ProxyIdentityStore(context, cipher, Json, preferences)
        val indexed = OwnerIndexedProxyIdentityStore(store)
        val id = ServerId.random()
        val incarnation = "55555555-5555-4555-8555-555555555555"
        val connection = Connection(CollieOrigin("https://gateway.example/c/"), "phone", "pair-c")
        val actor = actor(id, incarnation, connection, LaneId.create())
        repeat(256) { index ->
            val lease = indexed.capture(actor).first
            val event = ProxyBindingRetirement(index.toString().padStart(16, '0'), index + 1L, id.value, incarnation)
            assertTrue(indexed.commit(lease, record(actor), event))
        }
        val before = indexed.record(actor)!!.revision
        assertEquals(256, store.pendingRetirements().size)
        val next = ProxyBindingRetirement("0000000000000256", 257, id.value, incarnation)
        assertThrows(IllegalArgumentException::class.java) {
            indexed.commit(indexed.capture(actor).first, record(actor), next)
        }
        assertEquals(before, indexed.record(actor)!!.revision)
        assertEquals(256, store.pendingRetirements().size)
        assertEquals(256, ProxyIdentityStore(context, cipher, Json, preferences).pendingRetirements().size)
    }

    @Test fun originalOwnerRetirementSurvivesSuspensionAndRestartWithoutBorrowingSuccessor() {
        preferences.edit().clear().commit()
        val id = ServerId.random()
        val oldInc = "66666666-6666-4666-8666-666666666666"
        val nextInc = "77777777-7777-4777-8777-777777777777"
        val connection = Connection(CollieOrigin("https://gateway.example/a/"), "phone", "pair-a")
        val old = actor(id, oldInc, connection, LaneId.create())
        val next = actor(id, nextInc, connection, LaneId.create())
        val store = ProxyIdentityStore(context, cipher, Json, preferences)
        val indexed = OwnerIndexedProxyIdentityStore(store)
        assertTrue(indexed.commit(indexed.capture(old).first, record(old)))
        store.suspendPresentation(old)
        val restarted = ProxyIdentityStore(context, cipher, Json, preferences)
        val restartedIndexed = OwnerIndexedProxyIdentityStore(restarted)
        assertTrue(restartedIndexed.commit(restartedIndexed.capture(next).first, record(next)))
        val binding = ProxyBindingWitness("https://issuer.example/", "operator", "thumbprint", "abcdefghijklmnop", 7)
        val nextRecord = restarted.record(next)!!
        assertTrue(restartedIndexed.commit(restartedIndexed.capture(next).first,
            nextRecord.copyCustody(binding = binding, tokens = ProxyTokens("access", "refresh", "operator", Long.MAX_VALUE,
                "thumbprint", "nonce", binding.bindingId, binding.revision))))
        val oldEvent = AuthorityRetirement(AuthorityInvalidation.DISCONNECTED, old.custodyOwner, true,
            old.connection, oldInc, old.key.connectionGeneration, old.navigationGeneration, laneId = old.laneId)
        assertTrue(restarted.retireOwned(oldEvent, removeRecord = true))
        assertNull(restartedIndexed.record(old))
        assertEquals(oldInc, restarted.pendingRetirements().single().credentialIncarnation)
        assertEquals("access", restartedIndexed.record(next)!!.tokens!!.accessToken)
        // The explicitly captured original owner still addresses its empty predecessor slot safely.
        assertFalse(restartedIndexed.retire(oldEvent, LaneOwner(id, oldInc), removeRecord = true))
        assertEquals("access", restartedIndexed.record(next)!!.tokens!!.accessToken)
    }

    @Test fun emptyOwnerSlotCanRetireItsLiveLeaseAndSavedCallbackRequiresExactCustody() {
        preferences.edit().clear().commit()
        val id = ServerId.random()
        val inc = "88888888-8888-4888-8888-888888888888"
        val connection = Connection(CollieOrigin("https://gateway.example/a/"), "phone", "pair-a")
        val a = actor(id, inc, connection, LaneId.create())
        val store = ProxyIdentityStore(context, cipher, Json, preferences)
        val indexed = OwnerIndexedProxyIdentityStore(store)
        val emptyLease = indexed.capture(a).first
        val emptyEvent = AuthorityRetirement(AuthorityInvalidation.DISCONNECTED, a.custodyOwner, true,
            a.connection, inc, a.key.connectionGeneration, a.navigationGeneration, laneId = a.laneId)
        assertTrue(indexed.retire(emptyEvent, LaneOwner(id, inc), removeRecord = true))
        assertFalse(indexed.current(emptyLease))

        val freshLease = indexed.capture(a).first
        val txRecord = record(a, "qualified-state")
        val transaction = txRecord.transaction!!
        val unstamped = txRecord.copyCustody(transaction = ProxyTransaction(transaction.state,
            transaction.nonce, transaction.verifier, transaction.expiresAt, transaction.connectionIdentity,
            transaction.connectionGeneration, transaction.processIdentity, custody = null))
        assertTrue(indexed.commit(freshLease, unstamped))
        assertNull(indexed.consume("qualified-state", a.key.pairedDeviceIdentity, a.key.connectionGeneration,
            "process", 1, a.custodyVersion, a))
        assertEquals("qualified-state", indexed.record(a)!!.transaction!!.state)
    }

    @Test fun corruptSiblingOutboxCannotBlockOriginalOwnerAttachmentRetirementOrRecovery() {
        preferences.edit().clear().commit()
        val store = ProxyIdentityStore(context, cipher, Json, preferences)
        val indexed = OwnerIndexedProxyIdentityStore(store)
        val idA = ServerId.random(); val idB = ServerId.random()
        val incA = "99999999-9999-4999-8999-999999999999"
        val incB = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val a = actor(idA, incA, Connection(CollieOrigin("https://gateway.example/a/"), "phone", "pair-a"), LaneId.create())
        val b = actor(idB, incB, Connection(CollieOrigin("https://gateway.example/b/"), "phone", "pair-b"), LaneId.create())
        val ownerA = LaneOwner(idA, incA); val ownerB = LaneOwner(idB, incB)
        assertTrue(indexed.commit(indexed.capture(a).first, record(a)))
        assertTrue(indexed.commit(indexed.capture(b).first, record(b)))
        fun retirement(actor: ScopedReadContext) = AuthorityRetirement(AuthorityInvalidation.DISCONNECTED,
            actor.custodyOwner, true, actor.connection, actor.connectionIncarnation,
            actor.key.connectionGeneration, actor.navigationGeneration, laneId = actor.laneId)
        assertTrue(indexed.retire(retirement(b), ownerB, removeRecord = true))
        val bOutboxKey = preferences.all.keys.single { it.startsWith("retirements:") }
        assertTrue(preferences.edit().putString(bOutboxKey, "corrupt-sibling-outbox").commit())

        ProxyHttpsFixture().use { fixture ->
            val coordinator = ProxySignInCoordinator(store, fixture.key, { a.connection }, { a }, fixture.client,
                actorCurrent = { it === a })
            val delivered = mutableListOf<ProxyBindingRetirement>()
            coordinator.bindingLifecycle.observeOwner(idA.value, incA, delivered::add).use {
                assertTrue(delivered.isEmpty())
                coordinator.retire(retirement(a), ownerA, removeRecord = true)
                assertEquals(listOf(ProxyBindingRetirement("abcdefghijklmnop", 7, idA.value, incA)), delivered)
                assertNull(indexed.record(a))
            }
            val restarted = ProxyIdentityStore(context, cipher, Json, preferences)
            val lifecycle = ProxyBindingLifecycle(restarted)
            val recovered = mutableListOf<ProxyBindingRetirement>()
            lifecycle.observeOwner(idA.value, incA, recovered::add).use {
                assertEquals(delivered, recovered)
                lifecycle.acknowledge(recovered.single())
                assertTrue(lifecycle.pending(ownerA).isEmpty())
            }
            assertEquals("corrupt-sibling-outbox", preferences.getString(bOutboxKey, null))
            assertThrows(Exception::class.java) { lifecycle.pending(ownerB) }
        }
    }

    @Test fun failedInitialOwnerDeliveryRollsBackItsListenerRegistration() {
        preferences.edit().clear().commit()
        val store = ProxyIdentityStore(context, cipher, Json, preferences)
        val indexed = OwnerIndexedProxyIdentityStore(store)
        val id = ServerId.random()
        val inc = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        val a = actor(id, inc, Connection(CollieOrigin("https://gateway.example/a/"), "phone", "pair-a"), LaneId.create())
        val event = ProxyBindingRetirement("abcdefghijklmnop", 7, id.value, inc)
        assertTrue(indexed.commit(indexed.capture(a).first, record(a), event))
        val lifecycle = ProxyBindingLifecycle(store)
        var deliveries = 0
        assertThrows(IllegalStateException::class.java) {
            lifecycle.observeOwner(id.value, inc) { deliveries++; error("controlled initial listener failure") }
        }
        assertEquals(1, deliveries)
        lifecycle.publish(event)
        assertEquals(1, deliveries)

        // An initial encrypted-read failure must also leave no registered callback behind.
        val key = preferences.all.keys.single { it.startsWith("retirements:") }
        assertTrue(preferences.edit().putString(key, "corrupt-original-outbox").commit())
        assertThrows(Exception::class.java) { lifecycle.observeOwner(id.value, inc) { deliveries++ } }
        lifecycle.publish(event)
        assertEquals(1, deliveries)
    }

    @Test fun legacyObserverReadsOnlyLegacyOutboxDespiteCorruptIndexedSibling() {
        preferences.edit().clear().commit()
        val store = ProxyIdentityStore(context, cipher, Json, preferences)
        val indexed = OwnerIndexedProxyIdentityStore(store)
        val id = ServerId.random()
        val inc = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val actor = actor(id, inc, Connection(CollieOrigin("https://gateway.example/a/"), "phone", "pair-a"), LaneId.create())
        val indexedEvent = ProxyBindingRetirement("abcdefghijklmnop", 7, id.value, inc)
        assertTrue(indexed.commit(indexed.capture(actor).first, record(actor), indexedEvent))
        val indexedKey = preferences.all.keys.single { it.startsWith("retirements:") }
        assertTrue(preferences.edit().putString(indexedKey, "corrupt-indexed-outbox").commit())
        val legacyEvent = ProxyBindingRetirement("legacybinding1234", 8)
        assertTrue(store.commit(store.capture().first, record(actor), legacyEvent))
        val lifecycle = ProxyBindingLifecycle(store)
        val delivered = mutableListOf<ProxyBindingRetirement>()
        lifecycle.observe {
            assertFalse(Thread.holdsLock(store))
            delivered += it
        }.use {
            assertEquals(listOf(legacyEvent), delivered)
            lifecycle.acknowledge(legacyEvent)
            assertTrue(store.pendingLegacyRetirements().isEmpty())
        }
        assertEquals("corrupt-indexed-outbox", preferences.getString(indexedKey, null))
        assertThrows(Exception::class.java) { lifecycle.pending(LaneOwner(id, inc)) }
    }

    @Test fun actualLegacyCoordinatorRetiresItsRecordWithoutReadingCorruptIndexedSibling() {
        preferences.edit().clear().commit()
        val store = ProxyIdentityStore(context, cipher, Json, preferences)
        val indexed = OwnerIndexedProxyIdentityStore(store)
        val inc = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val connection = Connection(CollieOrigin("https://gateway.example/a/"), "phone", "pair-a")
        val indexedActor = actor(ServerId.random(), inc, connection, LaneId.create())
        assertTrue(indexed.commit(indexed.capture(indexedActor).first, record(indexedActor)))
        val indexedKey = preferences.all.keys.single { it.startsWith("record:") }
        assertTrue(preferences.edit().putString(indexedKey, "corrupt-indexed-record").commit())
        val legacyLane = LaneId.create()
        val legacy = ScopedReadContext(indexedActor.key.copy(laneId = legacyLane), connection, 1,
            connectionIncarnation = inc, laneId = legacyLane)
        store.write(record(legacy))
        val lease = store.captureOwned(legacy).first
        val event = AuthorityRetirement(AuthorityInvalidation.DISCONNECTED, legacy.custodyOwner, true,
            connection, inc, legacy.key.connectionGeneration, legacy.navigationGeneration, laneId = legacy.laneId)
        ProxyHttpsFixture().use { fixture ->
            val coordinator = ProxySignInCoordinator(store, fixture.key, { connection }, { legacy }, fixture.client)
            val delivered = mutableListOf<ProxyBindingRetirement>()
            coordinator.bindingLifecycle.observe(delivered::add).use {
                coordinator.retire(event, removeRecord = true)
                assertNull(store.record())
                assertFalse(store.current(lease))
                assertEquals(listOf(ProxyBindingRetirement("abcdefghijklmnop", 7)), delivered)
            }
        }
        assertEquals("corrupt-indexed-record", preferences.getString(indexedKey, null))
        assertThrows(Exception::class.java) { indexed.record(indexedActor) }
    }

    private fun assertNotNullAndReturn(value: ProxyBindingRetirement?): ProxyBindingRetirement {
        assertNotNull(value)
        return requireNotNull(value)
    }

    private fun ScopedReadContext.copyMissingIncarnationForTest(): ScopedReadContext = ScopedReadContext(
        key, connection, navigationGeneration, connectionIncarnation = null, committedStore = false,
        committedSnapshot = null, laneId = laneId, committedServerId = committedServerId,
    )
}
