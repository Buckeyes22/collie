package com.lateapex.collie.ui

import com.lateapex.collie.data.AuthorityInvalidation
import com.lateapex.collie.data.AuthorityRetirement
import com.lateapex.collie.data.LaneId
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.ScopedRequestKey
import com.lateapex.collie.data.custodyOwner
import com.lateapex.collie.data.savedServerCustodyRoute
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID

/** Inert actor snapshots exercise the actual process-only production handoff, with no transport. */
@RunWith(RobolectricTestRunner::class)
class ProxyCallbackHandoffTest {
    private val connection = Connection(CollieOrigin("https://callback.fixture/"), "paired-device", "fixture-token")
    private val incarnation = UUID.randomUUID().toString()
    private fun actor(serverId: ServerId? = null, lane: LaneId = LaneId.create(), navigation: Long = 1, connectionIncarnation: String? = incarnation) = ScopedReadContext(
        ScopedRequestKey(connection.origin.value, 1, "paired-owner", 0, "peer", "session", "w1:p1", lane),
        connection, navigation, Scope("peer", "session"), connectionIncarnation, true, null, "fixture-process", lane, serverId,
    )
    private fun retirement(actor: ScopedReadContext, reason: AuthorityInvalidation) = AuthorityRetirement(
        reason, actor.custodyOwner, true, connection, actor.connectionIncarnation, actor.key.connectionGeneration,
        actor.navigationGeneration, actor.custodyProcessIdentity, laneId = actor.laneId,
    )
    @Before fun clearBefore() { ProxyCallbackHandoff.retire() }
    @After fun clearAfter() { ProxyCallbackHandoff.retire() }

    @Test fun ownerWideSavedRetirementRemovesOnlyOriginalSavedIdAndKeepsOtherSavedAndUnownedCallbacks() {
        val serverA = ServerId.random()
        val a1 = actor(serverA); val a2 = actor(serverA); val b = actor(ServerId.random())
        assertEquals(a1.custodyOwner, b.custodyOwner)
        assertEquals(a1.key.connectionGeneration, b.key.connectionGeneration)
        assertEquals(a1.navigationGeneration, b.navigationGeneration)
        val idA1 = ProxyCallbackHandoff.put("callback-a1", a1)
        val idA2 = ProxyCallbackHandoff.put("callback-a2", a2)
        val idB = ProxyCallbackHandoff.put("callback-b", b)
        val unowned = ProxyCallbackHandoff.put("callback-unowned")
        val event = retirement(a1, AuthorityInvalidation.DISCONNECTED)
        assertTrue("owner-only cleanup would also match B", event.affects(b))
        ProxyCallbackHandoff.retire(event, a1.savedServerCustodyRoute())
        assertNull(ProxyCallbackHandoff.consumeOwned(idA1)); assertNull(ProxyCallbackHandoff.consumeOwned(idA2))
        val kept = ProxyCallbackHandoff.consumeOwned(idB)!!
        assertSame(b, kept.actor); assertEquals("callback-b", kept.callback)
        assertEquals("callback-unowned", ProxyCallbackHandoff.consume(unowned))
        assertNull(ProxyCallbackHandoff.consumeOwned(idB))
    }

    @Test fun legacyRetirementPreservesEveryCommittedSavedIdAndOnlyClearsLegacyAndUnownedEntries() {
        val legacy = actor(); val a = actor(ServerId.random()); val b = actor(ServerId.random())
        val legacyId = ProxyCallbackHandoff.put("callback-legacy", legacy)
        val unowned = ProxyCallbackHandoff.put("callback-unowned")
        val idA = ProxyCallbackHandoff.put("callback-a", a)
        val idB = ProxyCallbackHandoff.put("callback-b", b)
        ProxyCallbackHandoff.retire(retirement(legacy, AuthorityInvalidation.PAIRING_RETIRED))
        assertNull(ProxyCallbackHandoff.consume(legacyId)); assertNull(ProxyCallbackHandoff.consume(unowned))
        assertSame(a, ProxyCallbackHandoff.consumeOwned(idA)!!.actor)
        assertSame(b, ProxyCallbackHandoff.consumeOwned(idB)!!.actor)
    }

    @Test fun missingSavedIncarnationDoesNotTurnCommittedIdIntoLegacyCleanupProvenance() {
        val legacy = actor(connectionIncarnation = null)
        val incompleteSaved = actor(ServerId.random(), connectionIncarnation = null)
        assertNull(incompleteSaved.savedServerCustodyRoute())
        val legacyId = ProxyCallbackHandoff.put("callback-legacy", legacy)
        val savedId = ProxyCallbackHandoff.put("callback-incomplete-saved", incompleteSaved)
        val event = retirement(legacy, AuthorityInvalidation.DISCONNECTED)
        assertTrue(event.affects(incompleteSaved))
        ProxyCallbackHandoff.retire(event)
        assertNull(ProxyCallbackHandoff.consume(legacyId))
        assertSame(incompleteSaved, ProxyCallbackHandoff.consumeOwned(savedId)!!.actor)
    }

    @Test fun localSavedRetirementKeepsSiblingLaneSuccessorAndOtherSavedIdWithMatchingCounters() {
        val serverA = ServerId.random(); val a1 = actor(serverA)
        val a2 = actor(serverA); val successor = actor(serverA, a1.laneId, navigation = 2)
        val b = actor(ServerId.random(), a1.laneId)
        val idA1 = ProxyCallbackHandoff.put("callback-a1", a1)
        val idA2 = ProxyCallbackHandoff.put("callback-a2", a2)
        val successorId = ProxyCallbackHandoff.put("callback-successor", successor)
        val idB = ProxyCallbackHandoff.put("callback-b", b)
        ProxyCallbackHandoff.retire(retirement(a1, AuthorityInvalidation.SCOPE_CHANGED), a1.savedServerCustodyRoute())
        assertNull(ProxyCallbackHandoff.consume(idA1))
        assertSame(a2, ProxyCallbackHandoff.consumeOwned(idA2)!!.actor)
        assertSame(successor, ProxyCallbackHandoff.consumeOwned(successorId)!!.actor)
        assertSame(b, ProxyCallbackHandoff.consumeOwned(idB)!!.actor)
    }
}
