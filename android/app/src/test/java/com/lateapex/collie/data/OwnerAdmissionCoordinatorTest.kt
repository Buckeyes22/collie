package com.lateapex.collie.data

import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.multiserver.ContractServerRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class OwnerAdmissionCoordinatorTest {
    private companion object {
        fun connection(token: String = "secret") = Connection(CollieOrigin("https://a.example/"), "phone", token)
    }

    private class Fixture {
        val id = ServerId.random()
        val initialConnection = connection()
        val registry = ContractServerRegistry()
        val server = SavedServer(id, "A", initialConnection)
        val incarnation = "12345678-1234-1234-1234-123456789abc"
        val projection: ServerConnectionStore
        val owner = OwnerAdmissionWitness(id, initialConnection, incarnation)

        init {
            registry.insert(server, incarnation)
            projection = registry.projection(id)
        }

        fun replace(token: String): OwnerAdmissionWitness {
            val replacement = Connection(server.normalizedBaseUrl, "phone", token)
            assertTrue(registry.replaceCredential(projection.captureServerCommitted(), replacement) is RegistryMutationResult.Committed)
            val committed = projection.captureServerCommitted()
            return OwnerAdmissionWitness(id, committed.connection!!, committed.credentialIncarnationId!!)
        }
    }

    @Test fun closeFencesAllRegisteredLanesUntilExactAcknowledgementsThenAllowsFreshLeases() {
        val fixture = Fixture()
        val coordinator = OwnerAdmissionCoordinator()
        val owner = fixture.owner
        val a = LaneId.create()
        val b = LaneId.create()
        var aDelivery: OwnerAdmissionDelivery? = null
        var bDelivery: OwnerAdmissionDelivery? = null
        val regA = coordinator.registerLane(a) { aDelivery = it; true }
        val regB = coordinator.registerLane(b) { bDelivery = it; true }
        try {
            val leaseA = lease(owner, a, 3, 7)
            val leaseB = lease(owner, b, 3, 7)
            assertTrue(coordinator.capture(fixture.projection, owner, leaseA))
            assertTrue(coordinator.capture(fixture.projection, owner, leaseB))
            assertTrue(coordinator.isAllowed(fixture.projection, owner, leaseA))
            assertTrue(coordinator.isAllowed(fixture.projection, owner, leaseB))

            val work = coordinator.closeOwner(fixture.projection, owner, OwnerAdmissionCloseReason.ACCESS_FROZEN)!!
            assertEquals(setOf(leaseA, leaseB), work.recipients.map { it.lease }.toSet())
            assertFalse(coordinator.isAllowed(fixture.projection, owner, leaseA))
            assertFalse(coordinator.isAllowed(fixture.projection, owner, leaseB))
            assertNull(aDelivery)
            assertNull(bDelivery)

            // One ACK cannot reopen another lane while its cleanup is still in flight.
            assertTrue(coordinator.acknowledge(work.recipients.first()))
            assertFalse(coordinator.capture(fixture.projection, owner, leaseA.copy(navigationGeneration = 8)))
            assertFalse(coordinator.isAllowed(fixture.projection, owner, leaseB))
            assertTrue(coordinator.acknowledge(work.recipients.last()))
            val freshA = lease(owner, a, 3, 8)
            val freshB = lease(owner, b, 3, 8)
            assertTrue(coordinator.capture(fixture.projection, owner, freshA))
            assertTrue(coordinator.capture(fixture.projection, owner, freshB))
            assertTrue(coordinator.isAllowed(fixture.projection, owner, freshA))
            assertTrue(coordinator.isAllowed(fixture.projection, owner, freshB))
        } finally {
            regA.close(); regB.close()
        }
    }

    @Test fun callbacksRunOutsideCoordinatorLockAndStaleEventCannotAcknowledgeSuccessor() {
        val fixture = Fixture()
        val coordinator = OwnerAdmissionCoordinator()
        val old = fixture.owner
        val lane = LaneId.create()
        lateinit var oldDelivery: OwnerAdmissionDelivery
        val callbackProgressed = AtomicBoolean(false)
        val registration = coordinator.registerLane(lane) { delivery ->
            oldDelivery = delivery
            // A second thread must enter while this callback is active; same-thread monitor
            // re-entry would not prove that delivery runs outside the coordinator lock.
            val completed = CountDownLatch(1)
            val worker = Thread {
                coordinator.isAllowed(fixture.projection, delivery.witness, delivery.lease)
                completed.countDown()
            }
            worker.start()
            callbackProgressed.set(completed.await(1, TimeUnit.SECONDS))
            worker.join(1000)
            true
        }
        try {
            val oldLease = lease(old, lane, 1, 2)
            assertTrue(coordinator.capture(fixture.projection, old, oldLease))
            val oldWork = coordinator.closeOwner(fixture.projection, old, OwnerAdmissionCloseReason.ACCESS_FROZEN)!!
            val successor = fixture.replace("replacement")
            assertFalse(coordinator.capture(fixture.projection, old, lease(old, lane, 1, 3)))
            coordinator.deliver(oldWork)
            assertTrue(callbackProgressed.get())
            assertFalse(coordinator.acknowledge(oldDelivery))

            // The changed committed witness starts independent admission for this ServerId.
            val successorLease = lease(successor, lane, 2, 1)
            assertTrue(coordinator.capture(fixture.projection, successor, successorLease))
            assertTrue(coordinator.isAllowed(fixture.projection, successor, successorLease))
            assertNull(coordinator.closeOwner(fixture.projection, old, OwnerAdmissionCloseReason.PAIRING_RETIRED, permanent = true))
            assertTrue(coordinator.isAllowed(fixture.projection, successor, successorLease))
        } finally {
            coordinator.pendingDelivery(lane)?.let(coordinator::acknowledge)
            registration.close()
        }
    }

    @Test fun ownerControlBaselineDetectsSiblingChangeEvenWhenItsLocalBaselineWasEmpty() {
        val fixture = Fixture()
        val coordinator = OwnerAdmissionCoordinator()
        val owner = fixture.owner
        val overviewLane = LaneId.create()
        val interactiveLane = LaneId.create()
        val work = arrayListOf<OwnerAdmissionDelivery>()
        val overview = coordinator.registerLane(overviewLane) { work += it; true }
        val interactive = coordinator.registerLane(interactiveLane) { work += it; true }
        try {
            val overviewLease = lease(owner, overviewLane, 1, 3)
            val interactiveLease = lease(owner, interactiveLane, 1, 3)
            assertTrue(coordinator.capture(fixture.projection, owner, overviewLease))
            assertTrue(coordinator.capture(fixture.projection, owner, interactiveLease))
            assertNull(coordinator.observeControlAuthority(fixture.projection, owner, "lead-a/1"))
            assertNull(coordinator.observeControlAuthority(fixture.projection, owner, "lead-a/1"))
            val close = coordinator.observeControlAuthority(fixture.projection, owner, "lead-b/2")!!
            assertEquals(2, close.recipients.size)
            coordinator.deliver(close)
            assertEquals(2, work.size)
            assertFalse(coordinator.isAllowed(fixture.projection, owner, overviewLease))
            assertFalse(coordinator.isAllowed(fixture.projection, owner, interactiveLease))
        } finally {
            overview.close(); interactive.close()
        }
    }

    @Test fun overlappingCloseRetainsEveryOriginalAcknowledgementAndPermanentCloseNeverReopens() {
        val fixture = Fixture()
        val coordinator = OwnerAdmissionCoordinator()
        val owner = fixture.owner
        val lane = LaneId.create()
        val registration = coordinator.registerLane(lane) { false }
        try {
            val lease = lease(owner, lane, 1, 1)
            assertTrue(coordinator.capture(fixture.projection, owner, lease))
            val first = coordinator.closeOwner(fixture.projection, owner, OwnerAdmissionCloseReason.ACCESS_FROZEN)!!
            val second = coordinator.closeOwner(fixture.projection, owner, OwnerAdmissionCloseReason.CONTROL_AUTHORITY_CHANGED)!!
            assertTrue(coordinator.acknowledge(second.recipients.single()))
            assertFalse(coordinator.capture(fixture.projection, owner, lease.copy(navigationGeneration = 2)))
            assertTrue(coordinator.acknowledge(first.recipients.single()))
            assertFalse(coordinator.acknowledge(first.recipients.single()))
            assertTrue(coordinator.capture(fixture.projection, owner, lease.copy(navigationGeneration = 2)))
            val permanent = coordinator.closeOwner(fixture.projection, owner, OwnerAdmissionCloseReason.PAIRING_RETIRED, permanent = true)!!
            assertTrue(coordinator.acknowledge(permanent.recipients.single()))
            assertFalse(coordinator.capture(fixture.projection, owner, lease.copy(navigationGeneration = 3)))
        } finally {
            coordinator.pendingDelivery(lane)?.let(coordinator::acknowledge)
            registration.close()
        }
    }

    @Test fun failedDeliveryStaysClosedUntilSuccessfulDisposalSettlesExactLease() {
        val fixture = Fixture()
        val coordinator = OwnerAdmissionCoordinator()
        val owner = fixture.owner
        val lane = LaneId.create()
        val registration = coordinator.registerLane(lane) { false }
        val lease = lease(owner, lane, 1, 1)
        assertTrue(coordinator.capture(fixture.projection, owner, lease))
        val work = coordinator.closeOwner(fixture.projection, owner, OwnerAdmissionCloseReason.ACCESS_FROZEN)!!
        val replacementLane = LaneId.create()
        val replacement = coordinator.registerLane(replacementLane) { true }
        try {
            assertFalse(coordinator.capture(fixture.projection, owner, lease(owner, replacementLane, 1, 1)))
            coordinator.deliver(work)
            assertFalse(coordinator.capture(fixture.projection, owner, lease(owner, replacementLane, 1, 1)))
            // Unregister cannot replace the exact original cleanup acknowledgement.
            assertThrows(IllegalStateException::class.java) { registration.close() }
            assertEquals(work.eventId, coordinator.pendingDelivery(lane)!!.eventId)
            assertTrue(coordinator.acknowledge(work.recipients.single()))
            registration.close()
            assertTrue(coordinator.capture(fixture.projection, owner, lease(owner, replacementLane, 1, 1)))
        } finally {
            registration.close()
            replacement.close()
        }
    }

    @Test fun duplicateLaneRegistrationDoesNotReplaceTheOriginalHandler() {
        val coordinator = OwnerAdmissionCoordinator()
        val fixture = Fixture()
        val lane = LaneId.create()
        var originalDeliveries = 0
        val original = coordinator.registerLane(lane) { originalDeliveries++; true }
        try {
            assertThrows(IllegalStateException::class.java) { coordinator.registerLane(lane) { false } }
            val lease = lease(fixture.owner, lane, 1, 1)
            assertTrue(coordinator.capture(fixture.projection, fixture.owner, lease))
            val work = coordinator.closeOwner(fixture.projection, fixture.owner, OwnerAdmissionCloseReason.ACCESS_FROZEN)!!
            coordinator.deliver(work)
            assertEquals(1, originalDeliveries)
        } finally {
            original.close()
        }
    }

    @Test fun staleCaptureAndControlObservationCannotReplaceOrReopenASuccessorFreeze() {
        val fixture = Fixture()
        val coordinator = OwnerAdmissionCoordinator()
        val lane = LaneId.create()
        val registration = coordinator.registerLane(lane) { true }
        try {
            val old = fixture.owner
            val oldLease = lease(old, lane, 1, 1)
            assertTrue(coordinator.capture(fixture.projection, old, oldLease))

            val successor = fixture.replace("new-token")
            val successorLease = lease(successor, lane, 2, 1)
            assertTrue(coordinator.capture(fixture.projection, successor, successorLease))
            val successorClose = coordinator.closeOwner(fixture.projection, successor, OwnerAdmissionCloseReason.ACCESS_FROZEN)!!

            // These model a result/capture that passed its old local check before the replacement.
            assertFalse(coordinator.capture(fixture.projection, old, lease(old, lane, 1, 2)))
            assertNull(coordinator.observeControlAuthority(fixture.projection, old, "stale-lead/3"))
            assertFalse(coordinator.isAllowed(fixture.projection, successor, successorLease))

            coordinator.acknowledge(successorClose.recipients.single())
            val recovered = lease(successor, lane, 2, 2)
            assertTrue(coordinator.capture(fixture.projection, successor, recovered))
            assertTrue(coordinator.isAllowed(fixture.projection, successor, recovered))
        } finally {
            coordinator.pendingDelivery(lane)?.let(coordinator::acknowledge)
            registration.close()
        }
    }

    @Test fun unstartedOriginalSiblingAndPredecessorCleanupSurviveNewerBatches() {
        val fixture = Fixture()
        val coordinator = OwnerAdmissionCoordinator()
        val owner = fixture.owner
        val lanes = listOf(LaneId.create(), LaneId.create())
        var originalCallbacks = 0
        val handles = lanes.map { lane -> coordinator.registerLane(lane) {
            if (it.reason == OwnerAdmissionCloseReason.ACCESS_FROZEN) originalCallbacks++
            true
        } }
        try {
            lanes.forEach { assertTrue(coordinator.capture(fixture.projection, owner, lease(owner, it, 1, 1))) }
            val original = coordinator.closeOwner(fixture.projection, owner, OwnerAdmissionCloseReason.ACCESS_FROZEN)!!
            // Choose recipients explicitly: IdentityHashMap iteration order is deliberately irrelevant.
            val first = original.deliveries[0]
            val withheld = original.deliveries[1]
            assertTrue(first.first(first.second))
            assertTrue(coordinator.acknowledge(first.second))
            assertEquals(1, originalCallbacks)
            val newer = coordinator.closeOwner(fixture.projection, owner, OwnerAdmissionCloseReason.CONTROL_AUTHORITY_CHANGED)!!
            coordinator.deliver(newer)
            assertEquals(original.eventId, coordinator.pendingDelivery(withheld.second.lease.laneId)!!.eventId)
            assertFalse(coordinator.capture(fixture.projection, owner, lease(owner, first.second.lease.laneId, 1, 2)))

            val successor = fixture.replace("successor")
            val successorLease = lease(successor, first.second.lease.laneId, 2, 1)
            assertTrue(coordinator.capture(fixture.projection, successor, successorLease))
            val successorClose = coordinator.closeOwner(fixture.projection, successor, OwnerAdmissionCloseReason.ACCESS_FROZEN)!!
            assertEquals(original.eventId, coordinator.pendingDelivery(withheld.second.lease.laneId)!!.eventId)
            assertThrows(IllegalStateException::class.java) { handles[lanes.indexOf(withheld.second.lease.laneId)].close() }
            assertTrue(withheld.first(withheld.second))
            assertTrue(coordinator.acknowledge(withheld.second))
            assertEquals(2, originalCallbacks)
            assertFalse(coordinator.isAllowed(fixture.projection, successor, successorLease))
            assertTrue(coordinator.acknowledge(successorClose.recipients.single()))
            assertTrue(coordinator.capture(fixture.projection, successor, successorLease.copy(navigationGeneration = 2)))
        } finally {
            lanes.forEach { lane -> coordinator.pendingDelivery(lane)?.let(coordinator::acknowledge) }
            handles.forEach(AutoCloseable::close)
        }
    }

    private fun lease(owner: OwnerAdmissionWitness, lane: LaneId, connectionGeneration: Long, navigationGeneration: Long) =
        LanePublicationLease(LaneOwner(owner.serverId, owner.incarnation), lane, connectionGeneration, navigationGeneration)
}
