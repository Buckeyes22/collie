package com.lateapex.collie.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.AppContainer
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.ServerRuntimeFactory
import com.lateapex.collie.ServerRuntimeLane
import com.lateapex.collie.data.SavedServerRemovalResult
import com.lateapex.collie.data.removalOriginalOwner
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.NavigationMutationResult
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.OriginValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicIntegerArray

/** Saved dashboard children, imported pairing handoffs, and real controlled HTTPS requests. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = MainChildOwnerHandoffApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainChildOwnerHandoffTest {
    @Before fun useThisSandboxMainLooper() {
        Dispatchers.setMain(Handler(Looper.getMainLooper()).asCoroutineDispatcher("main-child-owner-fixture"))
    }
    @After fun restoreMainDispatcher() { Dispatchers.resetMain() }

    @Test fun savedDashboardSettingsChildReentersItsExactCommittedA() {
        Fixture().use { f ->
            val a = f.installA()
            val b = f.installB()
            f.select(b)
            val parent = f.openDashboard(a)
            try {
                await { f.snapshotRequests.get(0) > 0 }
                assertWireOwner(f, 0, a)
                assertEquals("A remains the task's owner while B is selected", b.serverId,
                    (f.app.container.dashboardNavigation.capture().selection as DashboardSelection.OneServer).serverId)
                val activity = parent.get()
                assertTrue(activity.findViewById<View>(R.id.settings_button).performClick())
                val childIntent = requireNotNull(shadowOf(activity).nextStartedActivity)
                assertEquals(SettingsActivity::class.java.name, childIntent.component?.className)
                assertEquals(a.serverId,
                    (ServerNavigationEnvelope.fromIntent(childIntent) as NavigationDecodeResult.Valid).envelope.serverId)
                assertNull(childIntent.data)
                val child = Robolectric.buildActivity(SettingsActivity::class.java, childIntent).create().start().resume()
                try {
                    val destination = ActivityServerDestination.retain(child.get(), f.app.container)
                    assertTrue(destination.available)
                    assertEquals(a.serverId, destination.serverId)
                    assertSame(a.connection, destination.repository.readContext()!!.connection)
                    val snapshot = runBlocking {
                        destination.repository.snapshot(expectedContext = destination.repository.readContext())
                    }
                    assertEquals("A's unique server marker is returned through the exact child lane",
                        "marker-a", (snapshot as ApiResult.Success).value.bridge)
                    assertEquals("A's saved credential serves the child", a.connection.token,
                        f.lastRequest(0)?.headers?.get("Authorization")?.removePrefix("Bearer "))
                    assertEquals("No child request is sent to selected B", 0, f.requests.get(1))
                } finally { child.pause().stop().destroy() }
            } finally { parent.pause().stop().destroy() }
        }
    }

    @Test fun queuedExactAChildRefusesAfterAIncarnationIsReplacedBeforeCreation() {
        Fixture().use { f ->
            val a = f.installA()
            val b = f.installB()
            val parent = f.openDashboard(a)
            try {
                val activity = parent.get()
                assertTrue(activity.findViewById<View>(R.id.settings_button).performClick())
                val childIntent = requireNotNull(shadowOf(activity).nextStartedActivity)
                val oldEnvelope = (ServerNavigationEnvelope.fromIntent(childIntent) as NavigationDecodeResult.Valid).envelope
                assertEquals(a.serverId, oldEnvelope.serverId)
                val successor = f.replace(a, "replacement-a")
                f.select(b)
                val before = f.requestCounts()
                val child = Robolectric.buildActivity(SettingsActivity::class.java, childIntent).create()
                try {
                    val destination = ActivityServerDestination.retain(child.get(), f.app.container)
                    assertFalse(destination.available)
                    assertFalse(destination.hasLane)
                    assertEquals(DestinationRefusal.CredentialReplaced,
                        (oldEnvelope.resolve(f.app.container.serverRegistry) as DestinationResolution.Refused).reason)
                    assertSame(successor.connection, f.app.container.serverRegistry.find(a.serverId)?.activeConnection)
                    assertNull(child.get().findViewById<View>(R.id.settings_pair_button))
                    assertEquals(before[0], f.requests.get(0))
                    assertEquals(before[1], f.requests.get(1))
                } finally { child.destroy() }
            } finally { parent.pause().stop().destroy() }
        }
    }

    @Test fun confirmedPairingImportChildKeepsExactMountedAWhenBIsSelected() {
        Fixture().use { f ->
            val a = f.installA()
            val b = f.installB()
            f.select(b)
            val imported = f.openImportedPairing(a, "ABCD-EF23")
            try {
                val pairingIntent = imported.pairingIntent
                assertEquals(ServerPairingActivity::class.java.name, pairingIntent.component?.className)
                assertEquals(a.serverId.value, pairingIntent.getStringExtra(ServerPairingActivity.EXTRA_SERVER_ID))
                assertEquals("The import carries A's captured incarnation", a.credentialIncarnation,
                    pairingIntent.getStringExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION))
                val form = imported.form()
                assertEquals("ABCD-EF23", requireNotNull(form.findViewWithTag<EditText>("pairing-code")).text.toString())
                assertEquals("No remote pairing request occurs before Pair", 0, f.pairRequests.get(0))
                assertEquals("B receives no import request", 0, f.requests.get(1))
                assertTrue("A's route is retained even while B is selected",
                    (f.app.container.dashboardNavigation.capture().selection as DashboardSelection.OneServer).serverId == b.serverId)
            } finally { imported.close() }
        }
    }

    @Test fun queuedImportedRepairRefusesReplacedAAndCannotOpenBBeforeCreation() {
        Fixture().use { f ->
            val a = f.installA()
            val b = f.installB()
            val imported = f.openImportedPairing(a, "ABCD-EF23", openPairing = false)
            try {
                val intent = Intent(imported.pairingIntent)
                assertTrue(intent.hasExtra(ServerPairingActivity.EXTRA_IMPORT_TICKET))
                val successor = f.replace(a, "successor-a")
                f.select(b)
                val before = f.requestCounts()
                val stale = Robolectric.buildActivity(ServerPairingActivity::class.java, intent).create()
                try {
                    assertNull("A spent continuation cannot create a second pairing form",
                        stale.get().findViewById<ViewGroup>(android.R.id.content).findViewWithTag<EditText>("pairing-code"))
                    assertSame(successor.connection, f.app.container.serverRegistry.find(a.serverId)?.activeConnection)
                    assertSame(b.connection, f.app.container.serverRegistry.find(b.serverId)?.activeConnection)
                    assertEquals(before[0], f.requests.get(0))
                    assertEquals(before[1], f.requests.get(1))
                } finally { stale.destroy() }
            } finally { imported.close() }
        }
    }

    @Test fun stoppedAParentCannotAdoptOrReadBSelectedWhileItWasStopped() {
        Fixture(holdSnapshot = true).use { f ->
            val a = f.installA()
            val parent = f.openDashboard(a)
            try {
                awaitHeldRequest("A's real dashboard snapshot request is held", f.snapshotEntered)
                parent.pause().stop()
                val b = f.installB()
                f.select(b)
                f.snapshotRelease.countDown()
                parent.start().resume()
                shadowOf(Looper.getMainLooper()).idle()
                val activity = parent.get()
                val destination = ActivityServerDestination.retain(activity, f.app.container)
                assertEquals("The stopped task keeps A's exact route", a.serverId, destination.serverId)
                assertTrue("A's held snapshot request reaches the saved endpoint", f.snapshotRequests.get(0) >= 1)
                assertEquals("Resuming cannot route a request through B", 0, f.requests.get(1))
                assertWireOwner(f, 0, a)
                assertEquals(b.serverId,
                    (f.app.container.dashboardNavigation.capture().selection as DashboardSelection.OneServer).serverId)
            } finally { f.snapshotRelease.countDown(); parent.pause().stop().destroy() }
        }
    }

    @Test fun restoredOwnerlessDashboardCannotBorrowNavigationSelectionB() {
        Fixture().use { f ->
            val b = f.installB()
            f.select(b)
            val savedState = Bundle()
            val controller = Robolectric.buildActivity(DashboardActivity::class.java, Intent(f.app, DashboardActivity::class.java))
                .create(savedState).start().resume()
            try {
                val activity = controller.get()
                assertFalse(ActivityServerDestination.retain(activity, f.app.container).hasLane)
                assertTrue("Restoration remains on the phone-local choose-server surface",
                    f.allText(activity.window.decorView).any { it.contains(activity.getString(R.string.startup_servers_choose)) })
                assertEquals(0, f.requests.get(0)); assertEquals(0, f.requests.get(1))
                assertEquals(b.serverId,
                    (f.app.container.dashboardNavigation.capture().selection as DashboardSelection.OneServer).serverId)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun ownerlessDashboardCreatedBeforeBExistsStaysLocalAfterBIsAdded() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(DashboardActivity::class.java).create().start().resume()
            try {
                val activity = controller.get()
                assertFalse(ActivityServerDestination.retain(activity, f.app.container).hasLane)
                val b = f.installB()
                f.select(b)
                controller.pause().stop().start().resume()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(ActivityServerDestination.retain(activity, f.app.container).hasLane)
                assertEquals(0, f.requests.get(0)); assertEquals(0, f.requests.get(1))
                assertFalse(f.allText(activity.window.decorView).any { it.contains("marker-b") || it.contains(f.https.endpoints[1].baseUrl) })
                assertNull(shadowOf(activity).nextStartedActivity)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun stoppedSavedDashboardRecreationKeepsExactAAndReadsOnlyItsMountedEndpoint() {
        Fixture(holdSnapshot = true).use { f ->
            val a = f.installA()
            val parent = f.openDashboard(a)
            try {
                awaitHeldRequest("The original A snapshot request is held", f.snapshotEntered)
                parent.pause().stop()
                f.snapshotRelease.countDown()
                f.installB()
                parent.recreate()
                val recreated = parent.get()
                parent.start().resume()
                await { f.requests.get(0) >= 2 }
                val destination = ActivityServerDestination.retain(recreated, f.app.container)
                assertTrue(destination.available)
                assertEquals(a.serverId, destination.serverId)
                assertSame(a.connection, destination.repository.readContext()!!.connection)
                assertWireOwner(f, 0, a)
                assertEquals(0, f.requests.get(1))
            } finally { f.snapshotRelease.countDown(); parent.pause().stop().destroy() }
        }
    }

    @Test fun stoppedStaleARecreationRefusesInsteadOfUsingSelectedB() {
        Fixture(holdSnapshot = true).use { f ->
            val a = f.installA()
            val parent = f.openDashboard(a)
            val originalDestination = ActivityServerDestination.retain(parent.get(), f.app.container)
            val originalRepository = originalDestination.repository
            val originalIntent = Intent(parent.get().intent)
            try {
                awaitHeldRequest("The original A snapshot request is held", f.snapshotEntered)
                parent.pause().stop()
                f.snapshotRelease.countDown()
                val successor = f.replace(a, "new-a-incarnation")
                val b = f.installB()
                f.select(b)
                val coldState = Bundle()
                parent.saveInstanceState(coldState)
                parent.recreate()
                val recreated = parent.get()
                parent.start().resume()
                shadowOf(Looper.getMainLooper()).idle()
                val destination = ActivityServerDestination.retain(recreated, f.app.container)
                assertFalse(destination.available)
                assertSame("Configuration retains the original inert destination", originalDestination, destination)
                assertSame(originalRepository, destination.repository)
                assertEquals(a.serverId, destination.serverId)
                assertEquals(a.credentialIncarnation, destination.credentialIncarnation)
                assertNull("The retained A lane cannot acquire its same-ID successor", destination.repository.readContext())
                val cold = Robolectric.buildActivity(DashboardActivity::class.java, Intent(originalIntent)).create(coldState)
                try {
                    val coldDestination = ActivityServerDestination.retain(cold.get(), f.app.container)
                    assertFalse("Fresh resolution of original A's stale incarnation is unavailable", coldDestination.available)
                    assertFalse("Cold restoration cannot allocate a successor lane", coldDestination.hasLane)
                } finally { cold.destroy() }
                assertSame(successor.connection, f.app.container.serverRegistry.find(a.serverId)?.activeConnection)
                assertNull(shadowOf(recreated).nextStartedActivity)
                assertEquals(1, f.snapshotRequests.get(0)); assertEquals(0, f.requests.get(1))
            } finally { f.snapshotRelease.countDown(); parent.pause().stop().destroy() }
        }
    }

    @Test fun heldAReadAfterRetirementCannotAdoptBOrReplayOnResume() {
        Fixture(holdSnapshot = true).use { f ->
            val a = f.installA()
            val parent = f.openDashboard(a)
            try {
                awaitHeldRequest("The original A snapshot request is held", f.snapshotEntered)
                val originalRead = f.captureHeldDashboardRead(parent.get(), a)
                parent.pause().stop()
                f.removeCompleted(a)
                assertTrue(originalRead.first.isActorRetired(originalRead.second))
                assertFalse(originalRead.first.isCurrent(originalRead.second))
                assertTrue("The original polling job was cancelled before the late response", originalRead.third.isCancelled)
                val b = f.installB(); f.select(b)
                f.snapshotRelease.countDown()
                parent.start().resume()
                shadowOf(Looper.getMainLooper()).idle()
                val activity = parent.get()
                assertFalse(ActivityServerDestination.retain(activity, f.app.container).available)
                assertEquals("Only the held original A snapshot read was dispatched", 1, f.snapshotRequests.get(0))
                assertEquals("Retirement never retargets the task to B", 0, f.requests.get(1))
                assertNull(shadowOf(activity).nextStartedActivity)
                assertSame(b.connection, f.app.container.serverRegistry.find(b.serverId)?.activeConnection)
            } finally { f.snapshotRelease.countDown(); parent.pause().stop().destroy() }
        }
    }

    @Test fun heldAReadCannotRecoverAuthorityAfterAtoBtoAUrlReuse() {
        Fixture(holdSnapshot = true).use { f ->
            val a = f.installA()
            val parent = f.openDashboard(a)
            try {
                awaitHeldRequest("The original A snapshot request is held", f.snapshotEntered)
                val originalRead = f.captureHeldDashboardRead(parent.get(), a)
                parent.pause().stop()
                f.removeCompleted(a)
                assertTrue(originalRead.first.isActorRetired(originalRead.second))
                assertFalse(originalRead.first.isCurrent(originalRead.second))
                assertTrue("The original polling job was cancelled before the late response", originalRead.third.isCancelled)
                val b = f.installB(); f.select(b)
                f.removeCompleted(b)
                val newA = f.installA()
                assertNotEquals("Re-added A receives a new saved ID", a.serverId, newA.serverId)
                f.snapshotRelease.countDown()
                parent.start().resume()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(ActivityServerDestination.retain(parent.get(), f.app.container).available)
                assertEquals(1, f.snapshotRequests.get(0))
                assertEquals("The held old A request cannot reach B or the re-added A", 0, f.requests.get(1))
                assertSame(newA.connection, f.app.container.serverRegistry.find(newA.serverId)?.activeConnection)
            } finally { f.snapshotRelease.countDown(); parent.pause().stop().destroy() }
        }
    }

    @Test fun importedRepairOpenedForARefusesBeforePairWhenAWasReplaced() {
        Fixture().use { f ->
            val a = f.installA()
            val imported = f.openImportedPairing(a, "ABCD-EF23")
            try {
                val successor = f.replace(a, "replacement-a")
                val form = imported.form()
                assertNull("Retirement clears imported code before Pair", form.findViewWithTag<EditText>("pairing-code"))
                val replacement = f.app.container.serverRegistry.find(a.serverId)
                assertSame(successor.connection, replacement?.activeConnection)
                assertEquals(0, f.pairRequests.get(0))
                assertNull(shadowOf(imported.pairing).nextStartedActivity)
            } finally { imported.close() }
        }
    }

    @Test fun heldRepairReplyCannotCommitOverBOrAutomaticallyRetryAfterLocalCasConflict() {
        Fixture(holdPair = true).use { f ->
            val a = f.installA()
            val b = f.installB(); f.select(b)
            val imported = f.openImportedPairing(a, "ABCD-EF23")
            try {
                val form = imported.form()
                requireNotNull(form.findViewWithTag<EditText>("device-label")).setText("phone A")
                f.awaitPairAction(form)
                requireNotNull(form.findViewWithTag<View>("submit")).performClick()
                awaitHeldRequest("The controlled real pairing POST is held", f.pairEntered)
                val originalAttempt = capturePairingAttempt(imported.pairing)
                val successor = f.replace(a, "successor-a")
                f.pairRelease.countDown()
                await { f.pairReturned.count == 0L && originalAttempt.isCompleted }
                assertNull("Exact retirement removes the imported form's private code", form.findViewWithTag<EditText>("pairing-code"))
                assertTrue(f.allText(imported.pairing.window.decorView).contains(
                    imported.pairing.getString(R.string.server_pairing_failure_unavailable)))
                assertSame("The exact CAS successor remains installed", successor.connection,
                    f.app.container.serverRegistry.find(a.serverId)?.activeConnection)
                assertSame("B remains unchanged", b.connection,
                    f.app.container.serverRegistry.find(b.serverId)?.activeConnection)
                assertEquals("The original pairing attempt is sent once", 1, f.pairRequests.get(0))
                assertEquals("No pairing request is sent to B", 0, f.pairRequests.get(1))
                assertNull("A lost local CAS cannot emit a successor child", shadowOf(imported.pairing).nextStartedActivity)
                assertWirePairAttempt(f, 0, a.connection.origin.value)
            } finally { f.pairRelease.countDown(); imported.close() }
        }
    }

    @Test fun heldRepairReplyCannotOverwriteReaddedAAfterAtoBtoAIncarnationAba() {
        Fixture(holdPair = true).use { f ->
            val a = f.installA()
            val b = f.installB(); f.select(b)
            val imported = f.openImportedPairing(a, "ABCD-EF23")
            try {
                val form = imported.form()
                requireNotNull(form.findViewWithTag<EditText>("device-label")).setText("phone A")
                f.awaitPairAction(form)
                requireNotNull(form.findViewWithTag<View>("submit")).performClick()
                awaitHeldRequest("The original A pairing POST is held", f.pairEntered)
                val originalAttempt = capturePairingAttempt(imported.pairing)
                f.removeCompleted(a)
                // B was already committed before the held repair. Use that exact original B;
                // a duplicate-origin second insert would never be a valid saved-server transition.
                f.select(b)
                assertSame(b.connection, f.app.container.serverRegistry.find(b.serverId)?.activeConnection)
                f.removeCompleted(b)
                val newA = f.installA()
                f.pairRelease.countDown()
                await { f.pairReturned.count == 0L && originalAttempt.isCompleted }
                assertNull("Exact retirement removes the imported form's private code", form.findViewWithTag<EditText>("pairing-code"))
                assertTrue(f.allText(imported.pairing.window.decorView).contains(
                    imported.pairing.getString(R.string.server_pairing_failure_unavailable)))
                assertNotEquals(a.serverId, newA.serverId)
                assertSame("The stale repair cannot replace the new A incarnation", newA.connection,
                    f.app.container.serverRegistry.find(newA.serverId)?.activeConnection)
                assertEquals(1, f.pairRequests.get(0)); assertEquals(0, f.pairRequests.get(1))
                assertNull(shadowOf(imported.pairing).nextStartedActivity)
            } finally { f.pairRelease.countDown(); imported.close() }
        }
    }

    @Test fun currentFirstAddPairsAThenRequiresItsNewExplicitSavedRoute() {
        Fixture().use { f ->
            assertTrue(f.app.container.serverRegistry.capture().records.isEmpty())
            val candidate = requireNotNull(LinkImportCoordinator.parseExternal(
                "${f.https.endpoints[0].baseUrl}settings?pair=ABCD-EF23"))
            val imported = f.openImportedPairing(candidate, null)
            try {
                val form = imported.form()
                requireNotNull(form.findViewWithTag<EditText>("server-name")).setText("First saved A")
                requireNotNull(form.findViewWithTag<EditText>("device-label")).setText("phone A")
                f.awaitPairAction(form)
                requireNotNull(form.findViewWithTag<View>("submit")).performClick()
                await { f.app.container.serverRegistry.capture().records.any { it.normalizedBaseUrl == candidate.origin } }
                val record = requireNotNull(f.app.container.serverRegistry.capture().records.singleOrNull {
                    it.normalizedBaseUrl == candidate.origin
                })
                await {
                    f.app.container.dashboardNavigation.capture().selection == DashboardSelection.OneServer(record.serverId)
                }
                val savedOwner = f.capture(record)
                assertTrue(record.activeConnection!!.isPaired)
                assertEquals("The successful Add selects its exact new saved ID", record.serverId,
                    (f.app.container.dashboardNavigation.capture().selection as DashboardSelection.OneServer).serverId)
                val address = ServerNavigationEnvelope(record.serverId,
                    NavigationTarget(NavigationTargetKind.SERVER_HOME), record.credentialIncarnationId)
                assertEquals(record.serverId,
                    ((address.resolve(f.app.container.serverRegistry) as DestinationResolution.Resolved).destination.serverId))
                assertEquals("Only the explicit A pair request reaches a server", 1, f.pairRequests.get(0))
                assertEquals(0, f.pairRequests.get(1))
                assertWirePairAttempt(f, 0, candidate.origin.value)
                val dashboard = f.openDashboard(savedOwner)
                try {
                    await { f.snapshotRequests.get(0) > 0 }
                    assertWireOwner(f, 0, savedOwner)
                } finally { dashboard.pause().stop().destroy() }
            } finally { imported.close() }
        }
    }

    private fun assertWireOwner(f: Fixture, endpoint: Int, owner: SavedFixtureOwner) {
        val requests = f.seen.filter { it.endpoint == endpoint && it.request.url.encodedPath.endsWith("/api/snapshot") }
        assertTrue("A real HTTPS dashboard snapshot reaches the exact saved endpoint", requests.isNotEmpty())
        val mount = f.https.endpoints[endpoint].identity.mount
        assertTrue(requests.all { it.request.url.encodedPath.startsWith(mount) })
        assertTrue(requests.all { it.request.headers["Authorization"] == "Bearer ${owner.connection.token}" })
    }

    private fun assertWirePairAttempt(f: Fixture, endpoint: Int, origin: String) {
        val pair = f.seen.filter { it.endpoint == endpoint && it.request.url.encodedPath.endsWith("/api/pair") }
        assertEquals(1, pair.size)
        assertTrue(pair.single().request.url.toString().startsWith(origin))
        assertNull("Initial pairing never reuses a saved bearer token", pair.single().request.headers["Authorization"])
    }

    private fun awaitHeldRequest(message: String, entered: CountDownLatch) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (entered.count != 0L && System.nanoTime() < deadline) {
            // The actual Main dispatcher is intentionally a paused Android Handler. Dispatch
            // the original gesture before waiting for its real HTTPS server checkpoint.
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertEquals(message, 0L, entered.count)
    }

    private fun capturePairingAttempt(activity: ServerPairingActivity): kotlinx.coroutines.Job {
        val controller = ServerPairingActivity::class.java.getDeclaredField("controller").apply { isAccessible = true }
            .get(activity) as ServerPairingController
        @Suppress("UNCHECKED_CAST")
        val current = ServerPairingController::class.java.getDeclaredField("job").apply { isAccessible = true }
            .get(controller) as java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?>
        return requireNotNull(current.get())
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        assertTrue("The controlled owner operation reaches its bounded checkpoint", condition())
    }

    private class ImportedPairing(
        val previewController: org.robolectric.android.controller.ActivityController<LinkImportActivity>,
        val dashboardController: org.robolectric.android.controller.ActivityController<DashboardActivity>,
        val pairingIntent: Intent,
        val pairingController: org.robolectric.android.controller.ActivityController<ServerPairingActivity>?,
    ) : AutoCloseable {
        val pairing get() = requireNotNull(pairingController).get()
        fun form() = pairing.findViewById<ViewGroup>(android.R.id.content)
        override fun close() {
            pairingController?.pause()?.stop()?.destroy()
            dashboardController.pause().stop().destroy()
            previewController.pause().stop().destroy()
        }
    }

    private inner class Fixture(
        private val holdSnapshot: Boolean = false,
        private val holdPair: Boolean = false,
    ) : AutoCloseable {
        val app = ApplicationProvider.getApplicationContext<MainChildOwnerHandoffApplication>()
        val https get() = app.https
        val requests = AtomicIntegerArray(2)
        val snapshotRequests = AtomicIntegerArray(2)
        val pairRequests = AtomicIntegerArray(2)
        val snapshotEntered = CountDownLatch(1)
        val snapshotRelease = CountDownLatch(1)
        val pairEntered = CountDownLatch(1)
        val pairRelease = CountDownLatch(1)
        val pairReturned = CountDownLatch(1)
        val seen = Collections.synchronizedList(mutableListOf<Seen>())
        private val owners = mutableListOf<SavedFixtureOwner>()
        // Observe existing publication only: no lane resolution, actor construction, or API replacement.
        private val originalLanes = CopyOnWriteArrayList<ServerRuntimeLane>()
        private val factory = runtimeFactoryForFixture(app.container) as ServerRuntimeFactory
        private lateinit var priorPublicationHook: (ServerRuntimeLane) -> Unit
        private val observedPublicationHook: (ServerRuntimeLane) -> Unit = { lane ->
            priorPublicationHook(lane)
            originalLanes += lane
        }
        private val cleanupPhase = AtomicReference("idle")

        init {
            check(app.container.serverOwnedEntryPointsEnabled)
            LegacyFixtureDependencies.arm(app.container)
            https.endpoints.forEachIndexed { index, endpoint ->
                endpoint.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        requests.incrementAndGet(index)
                        val path = request.url.encodedPath
                        if (path.endsWith("/api/pair")) {
                            pairRequests.incrementAndGet(index)
                            seen += Seen(index, request)
                            if (holdPair && index == 0) {
                                pairEntered.countDown()
                                check(pairRelease.await(20, TimeUnit.SECONDS)) { "Fixture pairing response must be released" }
                                pairReturned.countDown()
                            }
                            return response("""{"token":"paired-token-${endpoint.identity.id}","label":"${endpoint.identity.id}"}""")
                        }
                        if (path.endsWith("/api/snapshot")) snapshotRequests.incrementAndGet(index)
                        seen += Seen(index, request)
                        if (holdSnapshot && index == 0 && path.endsWith("/api/snapshot")) {
                            snapshotEntered.countDown()
                            check(snapshotRelease.await(20, TimeUnit.SECONDS)) { "Fixture snapshot response must be released" }
                        }
                        val body = when {
                            path.endsWith("/api/health") -> endpoint.healthResponse()
                            path.endsWith("/api/snapshot") -> endpoint.snapshotResponse()
                            path.endsWith("/api/config") -> endpoint.configResponse()
                            path.endsWith("/api/refresh") -> """{"ok":true}"""
                            else -> "{}"
                        }
                        return response(body)
                    }
                }
            }
            priorPublicationHook = factory.beforeLanePublicationForTesting
            factory.beforeLanePublicationForTesting = observedPublicationHook
        }

        fun installA() = install(0, "saved A")
        fun installB() = install(1, "saved B")

        private fun install(endpoint: Int, label: String): SavedFixtureOwner {
            val connection = Connection(OriginValidator().requireValid(https.endpoints[endpoint].baseUrl), label,
                https.endpoints[endpoint].identity.token)
            return LegacyFixtureDependencies.captureOwner(app.container, connection).also(owners::add)
        }

        fun replace(owner: SavedFixtureOwner, token: String): SavedFixtureOwner {
            val next = Connection(owner.connection.origin, "${owner.connection.label} successor", token)
            val result = owner.replaceCredential(next)
            return LegacyFixtureDependencies.captureCommittedSuccessor(app.container, owner, result, next)
                .also(owners::add)
        }

        fun removeCompleted(owner: SavedFixtureOwner) {
            val graph = app.container
            val originalRecord = owner.record
            val previousOperations = graph.serverRegistry.removalReceipts().map { it.operationId }.toSet()
            val worker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
                Thread(task, "main-child-cleanup").apply { isDaemon = true }
            }
            // Keep the existing five-second frontier and five-second retry windows. Readiness and
            // initial removal now share the first window rather than adding another timeout.
            val frontierDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            try {
                awaitMain(worker.submit {
                    cleanupPhase.set("original-manager-readiness")
                    graph.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                }, frontierDeadline, "The actual original canonical runtime must be ready")
                val runtime = requireNotNull(graph.serverRuntimeManager.find(owner.serverId))
                assertEquals(owner.serverId, runtime.owner.serverId)
                assertEquals(owner.credentialIncarnation, runtime.owner.credentialIncarnation)
                assertSame(owner.connection, runtime.record.connection)
                val canonical = runtime.lanes()
                assertEquals(3, canonical.size)
                val captured = originalLanes.filter { it.owner == runtime.owner }
                assertTrue("All three actual canonical repositories were observed", canonical.all { it in captured })
                captured.forEach { lane ->
                    val committed = lane.connectionStore.captureServerCommitted()
                    assertEquals(originalRecord.serverId, committed.serverId)
                    assertEquals(originalRecord.credentialIncarnationId, committed.credentialIncarnationId)
                    assertSame(originalRecord.connection, committed.connection)
                }
                val initial = awaitMain(worker.submit<SavedServerRemovalResult> {
                    cleanupPhase.set("original-remove")
                    graph.serverRemovalCoordinator.remove(originalRecord)
                }, frontierDeadline, "The original removal must return its actual result")
                val operationId = when (initial) {
                    is SavedServerRemovalResult.Completed -> initial.status.operationId
                    is SavedServerRemovalResult.Pending -> initial.status.operationId
                    else -> throw AssertionError("Original removal returned an unsupported outcome: $initial")
                }
                assertFalse(operationId in previousOperations)
                fun receipt() = graph.serverRegistry.removalReceipts().single { it.operationId == operationId }.also {
                    assertEquals(originalRecord.serverId.value, it.serverId)
                    assertEquals("remove", it.kind)
                    assertEquals(originalRecord.credentialRevision, it.credentialRevision)
                    assertEquals(originalRecord.credentialIncarnationId, it.credentialIncarnation)
                    assertEquals(removalOriginalOwner(owner.connection, owner.credentialIncarnation), it.originalOwner)
                }
                receipt()
                val completed = if (initial is SavedServerRemovalResult.Pending) {
                    requireOriginalPending(initial, operationId, owner)
                    awaitMain(worker.submit { joinOriginalFrontier(captured) }, frontierDeadline,
                        "The original manager and every captured projection must actually ACK")
                    val retryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    awaitMain(worker.submit<SavedServerRemovalResult> {
                        cleanupPhase.set("original-receipt-retry:$operationId")
                        graph.serverRemovalCoordinator.retry(operationId)
                    }, retryDeadline, "One exact original receipt retry must complete")
                } else initial
                assertTrue("Original removal must durably complete: $completed; ${if (completed !is SavedServerRemovalResult.Completed) cleanupDiagnostics() else cleanupPhase.get()}",
                    completed is SavedServerRemovalResult.Completed)
                val status = (completed as SavedServerRemovalResult.Completed).status
                assertEquals(operationId, status.operationId)
                assertEquals(owner.serverId, status.serverId)
                assertEquals("remove", status.kind)
                assertTrue(status.complete)
                assertTrue("Every durable original cleanup ACK is mandatory", receipt().complete)
                assertNull(graph.serverRegistry.find(owner.serverId))
                assertTrue(graph.serverRemovalCoordinator.pending().none { it.operationId == operationId })
                captured.forEach { assertTrue("Every original repository must finish disposal: ${it.repository.laneId}",
                    it.repository.disposalComplete) }
            } finally { worker.shutdownNow() }
        }

        private fun requireOriginalPending(result: SavedServerRemovalResult.Pending, operationId: String,
            owner: SavedFixtureOwner) {
            assertEquals(operationId, result.status.operationId)
            assertEquals(owner.serverId, result.status.serverId)
            assertEquals("remove", result.status.kind)
            assertFalse(result.status.complete)
            assertTrue("Only original admission/runtime cleanup may remain: ${result.status.pendingStep}",
                result.status.pendingStep in setOf("original-admission", "original-runtimes"))
        }

        private fun joinOriginalFrontier(captured: List<ServerRuntimeLane>) {
            cleanupPhase.set("manager-frontier")
            app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting()
            captured.forEach { lane ->
                cleanupPhase.set("projection-frontier:${lane.kind}:${lane.repository.laneId}")
                lane.connectionStore.awaitPublicationForTesting()
            }
            cleanupPhase.set("frontier-acknowledged")
        }

        private fun <T> awaitMain(future: Future<T>, deadline: Long, message: String): T {
            while (!future.isDone && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertTrue("$message; ${if (!future.isDone) cleanupDiagnostics() else cleanupPhase.get()}",
                future.isDone && System.nanoTime() < deadline)
            return future.get(0, TimeUnit.SECONDS)
        }

        /** No private request/response data: exact queue phase, opaque IDs and relevant thread frames. */
        private fun cleanupDiagnostics(): String {
            val threads = Thread.getAllStackTraces().entries.filter { (thread, _) ->
                thread.name.contains("collie-runtime-reconciliation") ||
                    thread.name.contains("collie-server-connection-publisher") ||
                    thread.name.contains("main-child-cleanup") || thread.name.contains("SDK ")
            }.joinToString("\n") { (thread, frames) ->
                "${thread.name}:${thread.state}\n" + frames.take(24).joinToString("\n")
            }
            val lanes = originalLanes.joinToString { "${it.kind}:${it.repository.laneId}:disposed=${it.repository.disposalComplete}" }
            val pending = app.container.serverRemovalCoordinator.pending().joinToString {
                "${it.operationId}:${it.serverId}:${it.kind}:${it.pendingStep}"
            }
            return "phase=${cleanupPhase.get()}; lanes=[$lanes]; pending=[$pending]; " +
                "failure=${app.container.serverRemovalCoordinator.lastCleanupFailureForTesting}; threads=[$threads]"
        }

        fun captureHeldDashboardRead(activity: DashboardActivity, owner: SavedFixtureOwner):
            Triple<com.lateapex.collie.data.CollieRepository, com.lateapex.collie.data.ScopedReadContext, kotlinx.coroutines.Job> {
            val destination = ActivityServerDestination.retain(activity, app.container)
            assertEquals(owner.serverId, destination.serverId)
            assertEquals(owner.credentialIncarnation, destination.credentialIncarnation)
            val repo = destination.repository
            assertTrue("The actual Activity repository was observed before retirement",
                originalLanes.any { it.repository === repo && it.owner.serverId == owner.serverId &&
                    it.owner.credentialIncarnation == owner.credentialIncarnation })
            val vm = DashboardActivity::class.java.getDeclaredField("viewModel").apply { isAccessible = true }
                .get(activity) as MainViewModel
            val actor = requireNotNull(vm.originalContext)
            val job = requireNotNull(MainViewModel::class.java.getDeclaredField("pollingJob").apply { isAccessible = true }
                .get(vm) as kotlinx.coroutines.Job?)
            assertEquals(repo.laneId, actor.laneId)
            assertSame(owner.connection, actor.connection)
            assertTrue(repo.isCurrent(actor))
            return Triple(repo, actor, job)
        }

        fun select(owner: SavedFixtureOwner) {
            val capture = app.container.dashboardNavigation.capture()
            val result = app.container.dashboardNavigation.select(capture.revision,
                DashboardSelection.OneServer(owner.serverId))
            check(result is NavigationMutationResult.Committed)
        }

        fun openDashboard(owner: SavedFixtureOwner) = Robolectric.buildActivity(
            DashboardActivity::class.java,
            owner.envelope(NavigationTarget(NavigationTargetKind.SERVER_HOME)).putOn(Intent(app, DashboardActivity::class.java)),
        ).create().start().resume()

        fun openImportedPairing(owner: SavedFixtureOwner, code: String, openPairing: Boolean = true): ImportedPairing {
            val raw = "${owner.connection.origin.value}settings?pair=$code"
            val candidate = requireNotNull(LinkImportCoordinator.parseExternal(raw))
            val host = Robolectric.buildActivity(LinkImportActivity::class.java).create().get()
            val importOwner = try { requireNotNull(LinkImportOwner.captureFor(app, candidate, host)) }
                finally { host.finish() }
            return openImportedPairing(candidate, importOwner, openPairing)
        }

        fun openImportedPairing(candidate: LinkImportCoordinator.Candidate, owner: LinkImportOwner?, openPairing: Boolean = true): ImportedPairing {
            val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, owner))
            val previewController = Robolectric.buildActivity(LinkImportActivity::class.java,
                LinkImportActivity.intent(app).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).create().start().resume()
            val preview = previewController.get()
            check(preview.findViewById<View>(R.id.link_import_continue).performClick())
            val dashboardController = Robolectric.buildActivity(DashboardActivity::class.java,
                requireNotNull(shadowOf(preview).nextStartedActivity)).create()
            val dashboard = dashboardController.get()
            val pairingIntent = requireNotNull(shadowOf(dashboard).nextStartedActivity)
            check(pairingIntent.component?.className == ServerPairingActivity::class.java.name)
            val pairingController = if (openPairing) Robolectric.buildActivity(ServerPairingActivity::class.java,
                pairingIntent).create().start().resume() else null
            return ImportedPairing(previewController, dashboardController, pairingIntent, pairingController)
        }

        fun awaitPairAction(form: ViewGroup) {
            await { form.findViewWithTag<View>("submit")?.isEnabled == true }
        }

        fun lastRequest(endpoint: Int): RecordedRequest? = seen.lastOrNull { it.endpoint == endpoint }?.request
        fun requestCounts() = intArrayOf(requests.get(0), requests.get(1))
        fun capture(record: com.lateapex.collie.data.ServerRegistryRecord): SavedFixtureOwner =
            SavedFixtureOwner.committed(app.container, record).also(owners::add)

        fun allText(view: View): List<String> = when (view) {
            is TextView -> listOf(view.text.toString())
            is ViewGroup -> (0 until view.childCount).flatMap { allText(view.getChildAt(it)) }
            else -> emptyList()
        }

        override fun close() {
            snapshotRelease.countDown(); pairRelease.countDown()
            val graph = app.container
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            val worker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
                Thread(task, "main-child-cleanup").apply { isDaemon = true }
            }
            try {
                // Finish any already-started construction while this sandbox's Main still exists.
                awaitMain(worker.submit { joinOriginalFrontier(originalLanes.toList()) }, deadline,
                    "Teardown must drain the original manager and projection queues")
                owners.asReversed().forEach { owner ->
                    val record = graph.serverRegistry.find(owner.serverId)
                    if (record != null && record.credentialIncarnationId == owner.credentialIncarnation &&
                        record.activeConnection === owner.connection) {
                        val result = awaitMain(worker.submit<SavedServerRemovalResult> {
                            cleanupPhase.set("teardown-remove:${owner.serverId}")
                            graph.serverRemovalCoordinator.remove(record)
                        }, deadline, "Teardown removes only an exact still-current fixture owner")
                        assertTrue("Teardown must retain a real cleanup outcome: $result",
                            result is SavedServerRemovalResult.Completed || result is SavedServerRemovalResult.Pending)
                    }
                }
                awaitMain(worker.submit { joinOriginalFrontier(originalLanes.toList()) }, deadline,
                    "Teardown must ACK every observed original destination, including disposed handles")
                val ownedPending = graph.serverRegistry.removalReceipts().filter { receipt ->
                    !receipt.complete && owners.any { it.serverId.value == receipt.serverId }
                }
                ownedPending.forEach { receipt ->
                    val owner = owners.single { it.serverId.value == receipt.serverId &&
                        it.credentialIncarnation == receipt.credentialIncarnation &&
                        it.credentialRevision == receipt.credentialRevision &&
                        removalOriginalOwner(it.connection, it.credentialIncarnation) == receipt.originalOwner }
                    val pending = graph.serverRemovalCoordinator.pending().single { it.operationId == receipt.operationId }
                    assertEquals(owner.serverId, pending.serverId)
                    assertTrue("Teardown retries only documented original admission/runtime ACKs: ${pending.pendingStep}",
                        pending.pendingStep in setOf("original-admission", "original-runtimes"))
                    assertTrue(pending.kind in setOf("remove", "repair"))
                    val result = awaitMain(worker.submit<SavedServerRemovalResult> {
                        cleanupPhase.set("teardown-receipt-retry:${receipt.operationId}")
                        graph.serverRemovalCoordinator.retry(receipt.operationId)
                    }, deadline, "Teardown permits one local retry for this exact original receipt")
                    assertTrue("Teardown requires actual Completed: $result; ${if (result !is SavedServerRemovalResult.Completed) cleanupDiagnostics() else cleanupPhase.get()}",
                        result is SavedServerRemovalResult.Completed)
                    assertEquals(receipt.operationId, (result as SavedServerRemovalResult.Completed).status.operationId)
                    assertTrue(result.status.complete)
                    assertTrue(graph.serverRegistry.removalReceipts().single { it.operationId == receipt.operationId }.complete)
                }
                awaitMain(worker.submit { joinOriginalFrontier(originalLanes.toList()) }, deadline,
                    "No original callback queue may escape this live Main sandbox")
                assertTrue(graph.serverRemovalCoordinator.pending().none { pending -> owners.any { it.serverId == pending.serverId } })
                owners.forEach { assertNull("Every captured saved fixture row is retired", graph.serverRegistry.find(it.serverId)) }
                originalLanes.forEach { assertTrue("Every observed original repository finishes disposal", it.repository.disposalComplete) }
            } finally {
                worker.shutdownNow()
                // Restore the legacy fixture's own hook before it checks identity and restores its predecessor.
                if (factory.beforeLanePublicationForTesting === observedPublicationHook)
                    factory.beforeLanePublicationForTesting = priorPublicationHook
                try { LegacyFixtureDependencies.close(graph) } finally { https.close() }
            }
        }

        private fun response(body: String) = MockResponse.Builder()
            .code(200)
            .setHeader("Content-Type", "application/json")
            .body(body)
            .build()
    }

    private data class Seen(val endpoint: Int, val request: RecordedRequest)
}

/** The actual Ready application graph receives its controlled HTTPS client before construction. */
class MainChildOwnerHandoffApplication : CollieApplication() {
    internal val https by lazy { MultiEndpointHttpsFixture() }
    override fun createContainer(): AppContainer = AppContainer(this, AgentFixtureCipher(), https.client)
}

