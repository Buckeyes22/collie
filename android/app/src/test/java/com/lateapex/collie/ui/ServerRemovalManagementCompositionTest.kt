package com.lateapex.collie.ui

import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.R
import com.lateapex.collie.SavedPairingCompositionApplication
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.SavedServerRemovalResult
import com.lateapex.collie.data.ServerConnectionWitness
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import com.lateapex.collie.network.OriginValidator
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

/** Actual Main/Manage/dialog wiring over the production encrypted removal coordinator. */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(application = SavedPairingCompositionApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServerRemovalManagementCompositionTest {
    private val app get() = ApplicationProvider.getApplicationContext<SavedPairingCompositionApplication>()
    private val activities = mutableListOf<ActivityController<DashboardActivity>>()

    @After fun closeFixture() {
        app.container.serverRemovalCoordinator.beforeCleanupForTesting = {}
        activities.asReversed().forEach { runCatching { it.pause().stop().destroy() } }
        app.https.close()
    }

    @Test fun removingUnselectedBThroughManagePreservesOpenAActorAndCredentials() {
        val graph = app.container
        val a = graph.serverRegistry.capture().records.single()
        val b = addServer("Saved B", app.https.endpoints[1].baseUrl, "fixture-token-b")
        val beforeNavigation = graph.dashboardNavigation.capture()
        val aScope = beforeNavigation.scopes[a.serverId]
        assertTrue(graph.dashboardNavigation.rememberScope(beforeNavigation.revision, b.serverId,
            Scope("b-host", "b-session")) is com.lateapex.collie.data.NavigationMutationResult.Committed)
        val controller = mainFor(a, start = true)
        val activity = controller.get()
        val destination = ActivityServerDestination.retain(activity, graph)
        assertEquals(a.serverId, destination.serverId)
        assertEquals(a.credentialIncarnationId, destination.credentialIncarnation)
        assertTrue("The owning saved A lane must be live before opening management", destination.available)
        val actor = requireNotNull(destination.repository.readContext(requireNotNull(destination.target).scope))
        val picker = manage(activity)

        clickServerAction(activity, picker, b.savedServer.friendlyName, R.string.ms030_remove_locally)
        val confirmation = childDialog(picker)
        removeThroughManageCompleted(activity, picker, b, confirmation,
            originalActorCurrent = { destination.repository.isCurrent(actor) }, diagnostics = {
            val pending = graph.serverRemovalCoordinator.pending()
            "B row present=${graph.serverRegistry.find(b.serverId) != null}; " +
                "pending=${pending.map { Triple(it.serverId, it.operationId, it.pendingStep) }}; " +
                "cleanupFailure=${graph.serverRemovalCoordinator.lastCleanupFailureForTesting}; " +
                "original A actor current=${destination.repository.isCurrent(actor)}; " +
                "original A destination available=${destination.available}"
        })
        assertSame(a.connection, graph.serverRegistry.find(a.serverId)?.connection)
        assertEquals(a.credentialIncarnationId, graph.serverRegistry.find(a.serverId)?.credentialIncarnationId)
        assertTrue("A's original foreground actor remains admitted", destination.repository.isCurrent(actor))
        val afterNavigation = graph.dashboardNavigation.capture()
        assertEquals(DashboardSelection.OneServer(a.serverId), afterNavigation.selection)
        assertEquals("A's dashboard hint remains intact", aScope, afterNavigation.scopes[a.serverId])
        assertFalse("B's retired scope hint is removed", afterNavigation.scopes.containsKey(b.serverId))
        assertFalse("B removal does not leave the open A task", activity.isFinishing)
        assertNoPairOrRevokeRequest(app.https)
    }

    @Test fun pendingCleanupAppearsInManageAndItsExactRetryCompletesWithoutRemoteMutation() {
        val graph = app.container
        val a = graph.serverRegistry.capture().records.single()
        val b = addServer("Saved B", app.https.endpoints[1].baseUrl, "fixture-token-b")
        val controller = mainFor(a)
        val activity = controller.get()
        val destination = ActivityServerDestination.retain(activity, graph)
        val actor = requireNotNull(destination.repository.readContext(requireNotNull(destination.target).scope))
        val picker = manage(activity)
        graph.serverRemovalCoordinator.beforeCleanupForTesting = { step ->
            if (step == "retained-content") error("Controlled original-owner cleanup interruption")
        }

        clickServerAction(activity, picker, b.savedServer.friendlyName, R.string.ms030_remove_locally)
        childDialog(picker).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await(activity) { graph.serverRemovalCoordinator.pending().any { it.serverId == b.serverId } }
        val pending = graph.serverRemovalCoordinator.pending().single { it.serverId == b.serverId }
        await(activity) {
            descendants(rows(picker)).filterIsInstance<TextView>().any {
                it.text.toString().contains("was removed from this phone")
            }
        }
        val retry = descendants(rows(picker)).filterIsInstance<TextView>().single {
            it.text.toString() == activity.getString(R.string.ms030_retry_cleanup)
        }
        assertNull(graph.serverRegistry.find(b.serverId))
        assertTrue(destination.repository.isCurrent(actor))

        graph.serverRemovalCoordinator.beforeCleanupForTesting = {}
        retry.performClick()
        await(activity) { graph.serverRemovalCoordinator.pending().none { it.operationId == pending.operationId } }
        assertNull(graph.serverRegistry.find(b.serverId))
        assertSame(a.connection, graph.serverRegistry.find(a.serverId)?.connection)
        assertTrue(destination.repository.isCurrent(actor))
        assertNoPairOrRevokeRequest(app.https)
    }

    @Test fun heldConfirmationCannotRemoveARepairedCredentialSuccessor() {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val controller = mainFor(original)
        val activity = controller.get()
        val picker = manage(activity)
        clickServerAction(activity, picker, original.savedServer.friendlyName, R.string.ms030_remove_locally)
        val confirmation = childDialog(picker)
        assertTrue(confirmation.isShowing)

        val replacement = Connection(original.normalizedBaseUrl, "replacement phone", "replacement-token")
        val repaired = graph.serverRemovalCoordinator.replaceCredential(witness(original), replacement)
        assertTrue(repaired.mutation is RegistryMutationResult.Committed)
        idle()
        assertFalse("Registry publication retires the held confirmation", confirmation.isShowing)
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

        val successor = requireNotNull(graph.serverRegistry.find(original.serverId))
        assertSame(replacement, successor.connection)
        assertNotEquals(original.credentialIncarnationId, successor.credentialIncarnationId)
        assertNoPairOrRevokeRequest(app.https)
    }

    @Test fun stoppedPickerCannotInvokeHeldConfirmationOrRetryCallbacks() {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val target = addServer("Saved B", app.https.endpoints[1].baseUrl, "fixture-token-b")
        val originalEndpoint = app.https.endpoints.single { it.identity.id == "server-a" }
        repeat(8) { originalEndpoint.errorResponse(503, "collie", "fixture.read_only") }
        val controller = mainFor(original, start = true)
        val activity = controller.get()
        await(activity) { originalEndpoint.server.requestCount >= 3 }
        val picker = manage(activity)
        clickServerAction(activity, picker, target.savedServer.friendlyName, R.string.ms030_remove_locally)
        val heldConfirmation = childDialog(picker)
        val heldRemove = heldConfirmation.getButton(AlertDialog.BUTTON_POSITIVE)

        controller.pause().stop()
        heldRemove.performClick()
        assertSame(target.connection, graph.serverRegistry.find(target.serverId)?.connection)
        assertTrue(graph.serverRemovalCoordinator.pending().isEmpty())

        // Create an original cleanup obligation, reopen management, then keep its retry view after stop.
        graph.serverRemovalCoordinator.beforeCleanupForTesting = { step ->
            if (step == "retained-content") error("Controlled cleanup interruption")
        }
        val restarted = Robolectric.buildActivity(DashboardActivity::class.java, activity.intent)
            .create().start().resume().also(activities::add)
        await(restarted.get()) { originalEndpoint.server.requestCount >= 6 }
        val reopened = manage(restarted.get())
        clickServerAction(restarted.get(), reopened, target.savedServer.friendlyName, R.string.ms030_remove_locally)
        childDialog(reopened).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await(restarted.get()) { graph.serverRemovalCoordinator.pending().any { it.serverId == target.serverId } }
        val operationId = graph.serverRemovalCoordinator.pending().single { it.serverId == target.serverId }.operationId
        await(restarted.get()) {
            descendants(rows(reopened)).filterIsInstance<TextView>().any {
                it.text.toString() == restarted.get().getString(R.string.ms030_retry_cleanup)
            }
        }
        val heldRetry = descendants(rows(reopened)).filterIsInstance<TextView>().single {
            it.text.toString() == restarted.get().getString(R.string.ms030_retry_cleanup)
        }
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        graph.serverRemovalCoordinator.beforeCleanupForTesting = { step ->
            if (step == "retained-content") { attempts.incrementAndGet(); error("Retry boundary held") }
        }

        restarted.pause().stop()
        heldRetry.performClick()
        idle()

        assertEquals("Stopped picker cannot invoke retry", 0, attempts.get())
        assertEquals(operationId, graph.serverRemovalCoordinator.pending().single().operationId)
        assertNull(graph.serverRegistry.find(target.serverId))
        assertNoPairOrRevokeRequest(app.https)
    }

    @Test fun removingCurrentAWithNewerBSelectionReturnsOnlyToLocalHome() {
        val graph = app.container
        val a = graph.serverRegistry.capture().records.single()
        val b = addServer("Saved B", app.https.endpoints[1].baseUrl, "fixture-token-b")
        val controller = mainFor(a)
        val activity = controller.get()
        val destination = ActivityServerDestination.retain(activity, graph)
        assertEquals(a.serverId, destination.serverId)
        val navigation = graph.dashboardNavigation.capture()
        assertTrue(graph.dashboardNavigation.select(navigation.revision, DashboardSelection.OneServer(b.serverId))
            is com.lateapex.collie.data.NavigationMutationResult.Committed)
        val picker = manage(activity)

        clickServerAction(activity, picker, a.savedServer.friendlyName, R.string.ms030_remove_locally)
        childDialog(picker).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await(activity) { graph.serverRegistry.find(a.serverId) == null && activity.isFinishing }

        val localHome = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertTrue(localHome.getBooleanExtra("main.removal.local.home", false))
        assertFalse(localHome.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
        assertEquals(DashboardSelection.OneServer(b.serverId), graph.dashboardNavigation.capture().selection)
        val homeController = Robolectric.buildActivity(DashboardActivity::class.java, localHome)
            .create().start().resume().also(activities::add)
        val home = homeController.get()
        assertTrue(viewText(home.findViewById(android.R.id.content)).contains(home.getString(R.string.ms030_local_home)))
        assertFalse(home.intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
        assertEquals(b.serverId, graph.dashboardNavigation.capture().selection.let {
            (it as? DashboardSelection.OneServer)?.serverId
        })
        assertNoPairOrRevokeRequest(app.https)
    }

    private fun mainFor(record: ServerRegistryRecord, start: Boolean = false): ActivityController<DashboardActivity> {
        val graph = app.container
        val navigation = graph.dashboardNavigation.capture()
        val intent = ServerNavigationEnvelope(
            record.serverId,
            NavigationTarget(NavigationTargetKind.SERVER_HOME, navigation.scopes[record.serverId] ?: Scope()),
            expectedCredentialIncarnation = record.credentialIncarnationId,
        ).putOn(Intent(ApplicationProvider.getApplicationContext(), DashboardActivity::class.java))
        val controller = Robolectric.buildActivity(DashboardActivity::class.java, intent).create().also(activities::add)
        if (start) controller.start().resume()
        return controller
    }

    private fun manage(activity: DashboardActivity): ServerPickerManagement {
        DashboardActivity::class.java.getDeclaredMethod("openServerPicker").apply { isAccessible = true }.invoke(activity)
        val picker = DashboardActivity::class.java.getDeclaredField("serverPicker").apply { isAccessible = true }
            .get(activity) as ServerPickerManagement
        picker.showManageServers()
        idle()
        return picker
    }

    private fun clickServerAction(activity: DashboardActivity, picker: ServerPickerManagement, name: String, label: Int) {
        val row = descendants(rows(picker)).filterIsInstance<ViewGroup>().first {
            it.contentDescription?.toString()?.contains(name) == true
        }
        descendants(row).filterIsInstance<TextView>().single { it.text.toString() == activity.getString(label) }
            .performClick()
        idle()
    }

    private fun rows(picker: ServerPickerManagement): LinearLayout =
        ServerPickerManagement::class.java.getDeclaredField("activeRows").apply { isAccessible = true }
            .get(picker) as LinearLayout

    private fun childDialog(picker: ServerPickerManagement): AlertDialog =
        ServerPickerManagement::class.java.getDeclaredField("activeChildDialog").apply { isAccessible = true }
            .get(picker) as AlertDialog

    private fun addServer(name: String, url: String, token: String): ServerRegistryRecord {
        val graph = app.container
        val id = ServerId.random()
        val connection = Connection(OriginValidator().requireValid(url), "fixture phone", token)
        val result = graph.serverRegistry.insert(SavedServer(id, name, connection,
            sortOrder = graph.serverRegistry.capture().records.size))
        return (result as RegistryMutationResult.Committed).capture.find(id)!!
    }

    private fun witness(record: ServerRegistryRecord) = ServerConnectionWitness(
        record.serverId, record.credentialRevision, record.credentialIncarnationId, record.connection,
    )

    /** One positive Manage operation, including its supported exact-receipt cleanup retry.
     * The original ten-second budget includes readiness, actual Main ACKs and final completion. */
    private fun removeThroughManageCompleted(
        activity: DashboardActivity,
        picker: ServerPickerManagement,
        originalB: ServerRegistryRecord,
        confirmation: AlertDialog,
        originalActorCurrent: () -> Boolean,
        diagnostics: () -> String,
    ) {
        val graph = app.container
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        fun until(message: String, extraDiagnostics: () -> String = { "" }, condition: () -> Boolean) {
            while (System.nanoTime() < deadline) {
                idle()
                if (condition()) return
                Thread.sleep(5)
            }
            idle()
            assertTrue("$message. ${diagnostics()} ${extraDiagnostics()}", condition())
        }
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        fun joinFrontier(message: String, work: () -> Unit) {
            val frontier = worker.submit { work() }
            until(message) { frontier.isDone }
            frontier.get(0, TimeUnit.SECONDS)
        }
        try {
            // Settle the actual queued B construction before capturing its existing lane refs.
            // This is readiness for the positive flow, not a new resolution or actor admission.
            joinFrontier("The original B runtime must actually finish construction") {
                graph.serverRuntimeManager.awaitQueuedReconciliationForTesting()
            }
            val originalRuntime = requireNotNull(graph.serverRuntimeManager.find(originalB.serverId))
            assertEquals(originalB.serverId, originalRuntime.owner.serverId)
            assertEquals(originalB.credentialIncarnationId, originalRuntime.owner.credentialIncarnation)
            assertSame(originalB.connection, originalRuntime.record.connection)
            val originalLanes = originalRuntime.lanes().toList()
            assertEquals(3, originalLanes.size)
            originalLanes.forEach { lane ->
                assertEquals(originalRuntime.owner, lane.owner)
                val committed = lane.connectionStore.captureServerCommitted()
                assertEquals(originalB.serverId, committed.serverId)
                assertEquals(originalB.credentialIncarnationId, committed.credentialIncarnationId)
                assertSame(originalB.connection, committed.connection)
            }
            joinFrontier("The original B projection readiness must actually publish") {
                originalLanes.forEach { it.connectionStore.awaitPublicationForTesting() }
            }
            assertTrue("The same original A foreground actor is current before removal", originalActorCurrent())
            val removalRequests = ServerPickerManagement::class.java.getDeclaredField("removalRequests")
                .apply { isAccessible = true }.get(picker) as Set<*>
            assertTrue("No older Manage removal is in flight", removalRequests.isEmpty())
            val previousOperations = graph.serverRegistry.removalReceipts().map { it.operationId }.toSet()
            val originalBOwner = com.lateapex.collie.data.removalOriginalOwner(
                requireNotNull(originalB.connection), originalB.credentialIncarnationId)
            fun newExactBReceipt() = graph.serverRegistry.removalReceipts().singleOrNull {
                it.operationId !in previousOperations && it.serverId == originalB.serverId.value &&
                    it.kind == "remove" && it.credentialRevision == originalB.credentialRevision &&
                    it.credentialIncarnation == originalB.credentialIncarnationId && it.originalOwner == originalBOwner
            }
            fun callbackFacts(): String {
                fun pickerField(name: String): Any? = ServerPickerManagement::class.java.getDeclaredField(name)
                    .apply { isAccessible = true }.get(picker)
                val currentB = graph.serverRegistry.find(originalB.serverId)
                val receiptFacts = graph.serverRegistry.removalReceipts().map {
                    "${it.serverId}/${it.operationId}/${it.kind}/${it.credentialRevision}/${it.credentialIncarnation}/" +
                        "new=${it.operationId !in previousOperations}/ownerMatches=${it.originalOwner == originalBOwner}/complete=${it.complete}"
                }
                return "confirmationShowing=${confirmation.isShowing}; " +
                    "buttonEnabled=${confirmation.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled}; " +
                    "pickerEpoch=${pickerField("presentationEpoch")}; childGeneration=${pickerField("childGeneration")}; " +
                    "sameActiveChild=${pickerField("activeChildDialog") === confirmation}; requests=${removalRequests.toList()}; " +
                    "frozenB=${originalB.serverId}/${originalB.credentialRevision}/${originalB.credentialIncarnationId}; " +
                    "currentB=${currentB?.serverId}/${currentB?.credentialRevision}/${currentB?.credentialIncarnationId}/" +
                    "sameConnection=${currentB?.connection === originalB.connection}; receipts=$receiptFacts"
            }
            org.robolectric.shadows.ShadowToast.reset()
            assertTrue("The original confirmation remains visible before its positive callback. ${callbackFacts()}", confirmation.isShowing)
            assertTrue("The original confirmation button remains enabled. ${callbackFacts()}",
                confirmation.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
            assertTrue("The original ten-second budget still permits the removal gesture", System.nanoTime() < deadline)
            assertTrue(confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            // AppCompat posts the Builder positive callback to Main; performClick is not its completion.
            until("The actual Manage action uses the original B revision, in flight or durably committed",
                extraDiagnostics = ::callbackFacts) {
                removalRequests.any {
                    it is String && it.endsWith(":remove:${originalB.serverId.value}:${originalB.credentialRevision}")
                } || newExactBReceipt() != null
            }
            until("Actual Manage must publish its initial local-removal result") {
                graph.serverRegistry.find(originalB.serverId) == null && removalRequests.isEmpty()
            }
            val receipt = graph.serverRegistry.removalReceipts().single {
                it.serverId == originalB.serverId.value && it.kind == "remove"
            }
            assertFalse("The removal must create its own exact receipt", receipt.operationId in previousOperations)
            assertEquals(originalB.credentialRevision, receipt.credentialRevision)
            assertEquals(originalB.credentialIncarnationId, receipt.credentialIncarnation)
            assertEquals(com.lateapex.collie.data.removalOriginalOwner(
                requireNotNull(originalB.connection), originalB.credentialIncarnationId), receipt.originalOwner)
            val originalOperationId = receipt.operationId
            if (!receipt.complete) {
                val pending = graph.serverRemovalCoordinator.pending().single()
                assertEquals(originalB.serverId, pending.serverId)
                assertEquals(originalOperationId, pending.operationId)
                assertTrue("Only original admission/runtime cleanup may need the supported retry: ${pending.pendingStep}",
                    pending.pendingStep in setOf("original-admission", "original-runtimes"))
                assertEquals(activity.getString(R.string.ms030_cleanup_needs_retry),
                    org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
                joinFrontier("The original B cleanup frontier must actually ACK before retry") {
                    graph.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                    originalLanes.forEach { it.connectionStore.awaitPublicationForTesting() }
                }
                assertTrue("The same original A foreground actor survives B's pending cleanup", originalActorCurrent())
                val stillPending = graph.serverRemovalCoordinator.pending().single()
                assertEquals(originalOperationId, stillPending.operationId)
                assertEquals(originalB.serverId, stillPending.serverId)
                assertTrue(stillPending.pendingStep in setOf("original-admission", "original-runtimes"))
                val retry = descendants(rows(picker)).filterIsInstance<TextView>().single {
                    it.text.toString() == activity.getString(R.string.ms030_retry_cleanup) &&
                        it.contentDescription.toString().contains(originalB.savedServer.friendlyName) &&
                        it.contentDescription.toString().contains(originalB.normalizedBaseUrl.value)
                }
                // Exactly one real UI retry; its request key proves the original receipt ID.
                assertTrue("The original ten-second budget still permits this one retry", System.nanoTime() < deadline)
                assertTrue(retry.performClick())
                until("Manage retries only the original receipt, in flight or already completed",
                    extraDiagnostics = ::callbackFacts) {
                    removalRequests.any {
                        it is String && it.endsWith(":retry:$originalOperationId")
                    } || newExactBReceipt()?.let { it.operationId == originalOperationId && it.complete } == true
                }
                until("The one original-receipt Manage retry must publish its result") { removalRequests.isEmpty() }
            }
            assertTrue("The complete protocol remains within the original ten seconds", System.nanoTime() < deadline)
            val completed = graph.serverRegistry.removalReceipts().single { it.operationId == originalOperationId }
            assertTrue("The original durable removal must fully complete", completed.complete)
            assertEquals("Actual Manage must publish Completed, not merely row absence or Pending",
                activity.getString(R.string.ms030_local_cleanup_complete),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            assertNull(graph.serverRegistry.find(originalB.serverId))
            assertTrue("No cleanup obligation remains pending", graph.serverRemovalCoordinator.pending().isEmpty())
            originalLanes.forEach { assertTrue("Every original B repository completed disposal", it.repository.disposalComplete) }
        } finally { worker.shutdownNow() }
    }

    private fun await(
        activity: DashboardActivity,
        diagnostics: () -> String = { "" },
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            idle()
            if (condition()) { idle(); return }
            Thread.sleep(5)
        }
        idle()
        assertTrue("Actual Main/Manage removal flow reaches its requested state. ${diagnostics()}", condition())
    }

    private fun idle() { shadowOf(Looper.getMainLooper()).idle() }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun viewText(view: View): String = when (view) {
        is TextView -> view.text?.toString().orEmpty()
        is ViewGroup -> (0 until view.childCount).joinToString(" ") { viewText(view.getChildAt(it)) }
        else -> ""
    }

    private fun assertNoPairOrRevokeRequest(fixture: MultiEndpointHttpsFixture) {
        fixture.endpoints.forEach { endpoint ->
            while (true) {
                val request = endpoint.takeRequest(5, TimeUnit.MILLISECONDS) ?: break
                val path = request.url.encodedPath
                assertFalse("local removal/retry never pairs or revokes remotely", path.endsWith("/api/pair"))
                assertFalse("local removal/retry never issues a revocation request", path.contains("revoke", true))
            }
        }
    }
}
