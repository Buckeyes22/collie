package com.lateapex.collie.ui

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.R
import com.lateapex.collie.AppContainer
import com.lateapex.collie.ServerRuntimeFactory
import com.lateapex.collie.ServerRuntimeLane
import com.lateapex.collie.ServerRuntimeLaneKind
import com.lateapex.collie.SavedPairingCompositionApplication
import com.lateapex.collie.data.FieldUpdate
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.ServerConnectionWitness
import com.lateapex.collie.data.ServerMetadataPatch
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.domain.Connection
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job

/** Real imported Activity + service + encrypted registry with HTTPS replies held at custody boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SavedPairingCompositionApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServerPairingSavedCustodyTest {
    private val app get() = ApplicationProvider.getApplicationContext<SavedPairingCompositionApplication>()
    private val activities = mutableListOf<ActivityController<out Activity>>()
    private val gates = mutableListOf<CountDownLatch>()
    private var factory: ServerRuntimeFactory? = null

    @After fun closeFixture() {
        gates.forEach { it.countDown() }
        factory?.beforeLanePublicationForTesting = {}
        activities.asReversed().forEach { it.pause().stop().destroy() }
        app.https.close()
    }

    @Test fun siblingAndOwnMetadataDuringVerificationPreserveExactOwnedSavedResult() {
        val original = app.container.serverRegistry.capture().records.single()
        val pending = openAndSubmit(holdPair = false)
        awaitMain { pending.entered.count == 0L }
        val saved = created()
        assertEquals(saved.serverId, requireNotNull(pending.verification.get()).owner.serverId)
        assertEquals(saved.credentialIncarnationId, pending.verification.get()?.owner?.credentialIncarnation)
        assertNull("Verification is still suspended", shadowOf(pending.activity).resultIntent)
        assertTrue(app.container.serverRegistry.updateMetadata(original.serverId,
            patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("Sibling renamed"))) is RegistryMutationResult.Committed)
        assertTrue(app.container.serverRegistry.updateMetadata(saved.serverId,
            patch = ServerMetadataPatch(colorKey = FieldUpdate.Set("blue"))) is RegistryMutationResult.Committed)
        assertSame(saved.connection, app.container.serverRegistry.find(saved.serverId)?.connection)
        assertNotNull("Metadata notifications retain the committed form", pending.content.findViewWithTag<View>("status"))
        pending.release.countDown()
        awaitMain { shadowOf(pending.activity).resultIntent != null }
        val result = requireNotNull(ServerPairingActivity.parseResult(shadowOf(pending.activity).resultIntent))
        assertEquals(saved.serverId, result.serverId)
        assertEquals(saved.credentialIncarnationId, result.credentialIncarnation)
        assertTrue(pending.content.findViewWithTag<TextView>("status").text.contains("saved", true))
        assertEquals("One PAIR and one original saved-owner verification", 2, app.https.endpoints[1].server.requestCount)
        assertEquals(0, app.https.endpoints[0].server.requestCount)
    }

    @Test fun ownCredentialSuccessorDuringVerificationRetiresPrivateCopiesAndRejectsLateSavedResult() {
        val pending = openAndSubmit(holdPair = false)
        awaitMain { pending.entered.count == 0L }
        val saved = created()
        assertEquals(saved.serverId, requireNotNull(pending.verification.get()).owner.serverId)
        assertEquals(saved.credentialIncarnationId, pending.verification.get()?.owner?.credentialIncarnation)
        val successor = Connection(saved.normalizedBaseUrl, "replacement phone", "successor-token")
        assertTrue(app.container.serverRegistry.replaceCredential(witness(saved), successor) is RegistryMutationResult.Committed)
        assertRetired(pending)
        pending.release.countDown()
        finishOriginalVerificationCleanup(pending)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(pending.activity).resultCode)
        assertNull(shadowOf(pending.activity).resultIntent)
        assertSame(successor, app.container.serverRegistry.find(saved.serverId)?.connection)
        assertEquals(2, app.https.endpoints[1].server.requestCount)
    }

    @Test fun ownRemovalDuringVerificationCannotPublishTheFormerSavedCredential() {
        val pending = openAndSubmit(holdPair = false)
        awaitMain { pending.entered.count == 0L }
        val saved = created()
        assertEquals(saved.serverId, requireNotNull(pending.verification.get()).owner.serverId)
        assertEquals(saved.credentialIncarnationId, pending.verification.get()?.owner?.credentialIncarnation)
        assertTrue(app.container.serverRegistry.remove(witness(saved)) is RegistryMutationResult.Committed)
        assertRetired(pending)
        pending.release.countDown()
        finishOriginalVerificationCleanup(pending)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(pending.activity).resultCode)
        assertNull(shadowOf(pending.activity).resultIntent)
        assertNull(app.container.serverRegistry.find(saved.serverId))
        assertEquals(2, app.https.endpoints[1].server.requestCount)
    }

    @Test fun stoppedPresentationCannotPublishHeldVerificationOrReuseItsButtons() {
        val pending = openAndSubmit(holdPair = false)
        awaitMain { pending.entered.count == 0L }
        val saved = created()
        assertEquals(saved.serverId, requireNotNull(pending.verification.get()).owner.serverId)
        assertEquals(saved.credentialIncarnationId, pending.verification.get()?.owner?.credentialIncarnation)
        val heldSubmit = pending.content.findViewWithTag<View>("submit")
        pending.controller.pause().stop()
        activities.remove(pending.controller)
        assertEquals("", pending.code.text.toString())
        assertFalse(heldSubmit.performClick())
        pending.release.countDown()
        awaitMain { pending.attempt.isCompleted && pending.verification.get()?.repository?.disposalComplete == true }
        assertNull(shadowOf(pending.activity).resultIntent)
        assertSame(saved.connection, app.container.serverRegistry.find(saved.serverId)?.connection)
        assertEquals(2, app.https.endpoints[1].server.requestCount)
        pending.controller.destroy()
    }

    @Test fun stoppedImportedRequestCannotCommitItsLateRemoteSuccessOrDispatchANewGeneration() {
        val original = app.container.serverRegistry.capture()
        val pending = openAndSubmit(holdPair = true)
        awaitMain { pending.entered.count == 0L }
        val heldSubmit = pending.content.findViewWithTag<View>("submit")
        pending.controller.pause().stop()
        activities.remove(pending.controller)
        assertEquals("", pending.code.text.toString())
        assertFalse(heldSubmit.performClick())
        pending.release.countDown()
        // Drain both the cancelled transport and its original coroutine before inspecting custody.
        awaitMain { pending.attempt.isCompleted && app.https.client.dispatcher.runningCallsCount() == 0 }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(original, app.container.serverRegistry.capture())
        assertNull(shadowOf(pending.activity).resultIntent)
        assertEquals(1, app.https.endpoints[1].server.requestCount)
        assertEquals(0, app.https.endpoints[0].server.requestCount)
        pending.controller.destroy()
    }

    private fun finishOriginalVerificationCleanup(pending: Pending) {
        awaitMain { pending.attempt.isCompleted }
        val original = requireNotNull(pending.verification.get())
        assertTrue("The original verify coroutine requested lane disposal", original.repository.isDisposed)
        // Credential replacement/removal also drains sibling owner retirement. Join that real
        // queued work off Main, so Main can acknowledge its original private-copy cleanup.
        val joined = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val drain = Thread {
            try {
                app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                // Projection delivery has a separate serialized executor. Its actual original
                // retirement callback may still be waiting for Main's private-copy ACK.
                original.connectionStore.awaitPublicationForTesting()
            }
            catch (error: Throwable) { failure.set(error) }
            finally { joined.countDown() }
        }.apply { isDaemon = true; start() }
        awaitMain { joined.count == 0L }
        drain.join(1_000)
        failure.get()?.let { throw AssertionError("Original owner reconciliation failed", it) }
        if (!original.repository.disposalComplete) {
            // Pending cleanup deliberately retains this exact lane for a finite explicit retry.
            // This never opens a replacement lane or borrows its actor/credential.
            val acknowledged = requireNotNull(factory).dispose(original)
            assertTrue("Exact original pending cleanup must ACK on its supported retry: ${cleanupDiagnostic(pending, original)}",
                acknowledged)
        }
        assertTrue("The exact original verification repository completed cleanup: ${cleanupDiagnostic(pending, original)}",
            original.repository.disposalComplete)
    }

    /** Bounded failure facts only; never stringify an actor, Connection, request, or store row. */
    private fun cleanupDiagnostic(pending: Pending, lane: ServerRuntimeLane): String {
        val repo = lane.repository
        val facts = runCatching {
            val type = com.lateapex.collie.data.CollieRepository::class.java
            val admission = type.getDeclaredField("readAdmissionLock").apply { isAccessible = true }.get(repo)
            val tasks = synchronized(admission) {
                val retained = type.getDeclaredField("ownerCleanupTasks").apply { isAccessible = true }.get(repo) as Map<*, *>
                val reasons = retained.values.take(8).map { task ->
                    requireNotNull(task)
                    val delivery = task.javaClass.getDeclaredField("delivery").apply { isAccessible = true }.get(task)
                        as com.lateapex.collie.data.OwnerAdmissionDelivery
                    val running = task.javaClass.getDeclaredField("running").apply { isAccessible = true }.getBoolean(task)
                    "${delivery.reason.name}:running=$running"
                }
                "retainedTasks=${retained.size}, reasons=$reasons"
            }
            val coordinator = type.getDeclaredField("ownerAdmissionCoordinator").apply { isAccessible = true }.get(repo)
                as? com.lateapex.collie.data.OwnerAdmissionCoordinator
            val next = coordinator?.pendingDelivery(repo.laneId)
            "$tasks, pendingDeliveryPresent=${next != null}, nextPendingReason=${next?.reason?.name}"
        }.getOrElse { "diagnosticUnavailable=${it.javaClass.simpleName}" }
        return "jobComplete=${pending.attempt.isCompleted}, disposed=${repo.isDisposed}, disposalComplete=${repo.disposalComplete}, $facts"
    }

    private fun assertRetired(pending: Pending) {
        assertEquals("Retirement scrubs the actual detached view copies", "", pending.code.text.toString())
        assertEquals("", pending.origin.text.toString())
        assertNull(pending.activity.findViewById<ViewGroup>(android.R.id.content).findViewWithTag<View>("status"))
        assertEquals(Activity.RESULT_CANCELED, shadowOf(pending.activity).resultCode)
    }

    private fun created() = app.container.serverRegistry.capture().records.single {
        it.normalizedBaseUrl.value == app.https.endpoints[1].baseUrl
    }

    private fun witness(row: ServerRegistryRecord) = ServerConnectionWitness(row.serverId,
        row.credentialRevision, row.credentialIncarnationId, row.connection)

    private fun openAndSubmit(holdPair: Boolean): Pending {
        val endpoint = app.https.endpoints[1]
        val verification = AtomicReference<ServerRuntimeLane?>()
        val actualFactory = (AppContainer::class.java.getDeclaredField("runtimeFactory\$delegate")
            .apply { isAccessible = true }.get(app.container) as Lazy<*>).value as ServerRuntimeFactory
        factory = actualFactory
        actualFactory.beforeLanePublicationForTesting = { lane ->
            if (lane.kind == ServerRuntimeLaneKind.DESTINATION) {
                check(verification.compareAndSet(null, lane)) { "Unexpected second destination lane in imported verification fixture" }
            }
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also(gates::add)
        endpoint.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val isPair = request.url.encodedPath.endsWith("/api/pair")
                if (isPair == holdPair) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "Controlled pairing boundary was not released" }
                }
                return MockResponse.Builder().setHeader("Content-Type", "application/json")
                    .body(if (isPair) """{"token":"fixture-token-b","label":"new phone"}"""
                        else endpoint.snapshotResponse()).build()
            }
        }
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(
            requireNotNull(LinkImportCoordinator.parseExternal("${endpoint.baseUrl}settings?pair=ABCD-EF23")), null))
        val preview = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(app).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).setup().also(activities::add)
        assertTrue(preview.get().findViewById<View>(R.id.link_import_continue).performClick())
        val main = Robolectric.buildActivity(DashboardActivity::class.java,
            shadowOf(preview.get()).nextStartedActivity).create().also(activities::add)
        val controller = Robolectric.buildActivity(ServerPairingActivity::class.java,
            shadowOf(main.get()).nextStartedActivity).setup().also(activities::add)
        val activity = controller.get()
        val content = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        val code = content.findViewWithTag<EditText>("pairing-code")
        val origin = content.findViewWithTag<EditText>("server-origin")
        assertEquals("ABCD-EF23", code.text.toString())
        content.findViewWithTag<EditText>("server-name").setText("Saved B")
        content.findViewWithTag<EditText>("device-label").setText("phone B")
        assertTrue(content.findViewWithTag<View>("submit").performClick())
        val pairing = ServerPairingActivity::class.java.getDeclaredField("controller").apply { isAccessible = true }
            .get(activity) as ServerPairingController
        @Suppress("UNCHECKED_CAST")
        val job = ServerPairingController::class.java.getDeclaredField("job").apply { isAccessible = true }
            .get(pairing) as AtomicReference<Job?>
        return Pending(controller, content, code, origin, entered, release, requireNotNull(job.get()), verification)
    }

    private fun awaitMain(check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        assertTrue("Actual Activity/service work settles at the controlled boundary", check())
    }

    private data class Pending(
        val controller: ActivityController<ServerPairingActivity>,
        val content: ViewGroup,
        val code: EditText,
        val origin: EditText,
        val entered: CountDownLatch,
        val release: CountDownLatch,
        val attempt: Job,
        val verification: AtomicReference<ServerRuntimeLane?>,
    ) { val activity get() = controller.get() }
}
