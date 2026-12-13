package com.lateapex.collie.ui

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.EncryptedConnectionStore
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json

@RunWith(RobolectricTestRunner::class)
class AgentAutomationActivityTest {
    private lateinit var activityDestinations: LegacyActivityFixture
    @org.junit.Before fun installActivityDestinations() {
        activityDestinations = LegacyActivityFixture(ApplicationProvider.getApplicationContext())
    }
    @org.junit.After fun closeActivityDestinations() { activityDestinations.close() }
    private val app: CollieApplication = ApplicationProvider.getApplicationContext()
    private val address = PaneAddress(Scope(), "w1:p1")
    private fun info(label: String) = AgentAutomationInfo("w1:p1", "terminal-$label", "w1", "w1:t1", "runtime", "codex", "a".repeat(64), "b".repeat(64), "named", "idle", true, true, false, "0", "0")
    private fun drainUntil(label: String, predicate: () -> Boolean) {
        val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (!predicate() && System.nanoTime() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
        assertTrue(label, predicate())
    }
    private fun installResponseApi(api: CollieApi, store: com.lateapex.collie.data.ConnectionStore): SavedFixtureOwner {
        val responseRepository = CollieRepository(api, store, app.container.originValidator)
        val owner = activityDestinations.installRepository(responseRepository)
        responseRepository.dispose()
        return owner
    }
    private fun addressed(owner: SavedFixtureOwner, intent: android.content.Intent) =
        owner.envelope(NavigationTarget(NavigationTargetKind.AGENT, address.scope, subjectId = address.paneId)).putOn(intent)

    @Test fun shellStartsSelectedAgentThenRefreshesAndDeliversEachTypedActionOnce() {
        val store = EncryptedConnectionStore(app, AgentFixtureCipher(), Json, app.container.originValidator,
            app.getSharedPreferences("agent-ui-" + UUID.randomUUID(), Context.MODE_PRIVATE))
        store.save(Connection(CollieOrigin("https://agent.fixture/"), "A", "fixture-token"))
        val actions = mutableListOf<NamedAgentAction>()
        val requests = mutableSetOf<String>()
        val api = object : CollieApi by UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(
                mux = MuxConfigResponse(capabilities = mapOf("agentAutomation" to true, "agentWaits" to true)),
                control = ControlCapabilityResponse(mapOf("controlOperations" to true))), 200)
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(SnapshotResponse(
                "fixture", device = DeviceAuthorization(true, "fixture", true), agents = emptyList(), shellPanes = emptyList(),
                workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
            override suspend fun namedAgentControl(connection: Connection, address: PaneAddress): ApiResult<AgentAutomationResponse> {
                val current = info("A")
                val shell = current.copy(agent = null, name = null, sessionIdentity = null, processIdentity = null)
                return ApiResult.Success(AgentAutomationResponse(true, 1, if (actions.isEmpty()) shell else current, "c".repeat(64)), 200)
            }
            override suspend fun namedAgentRead(connection: Connection, address: PaneAddress, source: String, lines: Int) =
                ApiResult.Success(NamedAgentReadResponse(true, 1, address.paneId, "terminal-A", "> ready", false), 200)
            override suspend fun namedAgentList(connection: Connection, scope: Scope) = ApiResult.Success(
                NamedAgentListResponse(true, 1, listOf(info("B").copy(name = "second", paneId = "w1:p2"))), 200)
            override suspend fun namedAgentExplain(connection: Connection, address: PaneAddress) =
                ApiResult.Success(AgentExplainResponse(true, 1, AgentExplainDetails(address.paneId, "terminal-A", "codex",
                    "idle", "fixture manifest", null, null, null, true, false, false, false)), 200)
            override suspend fun namedAgentAction(connection: Connection, address: PaneAddress, id: String, witness: String,
                action: NamedAgentAction, expectedText: String?): ApiResult<AgentActionResponse> {
                assertEquals(this@AgentAutomationActivityTest.address, address)
                assertEquals("c".repeat(64), witness)
                assertTrue(requests.add(id))
                assertEquals(if (action is NamedAgentAction.Keys || action is NamedAgentAction.Input) "> ready" else null, expectedText)
                actions += action
                return ApiResult.Success(AgentActionResponse(true, 1,
                    ControlOperation(1, id, "succeeded", "agentAutomation", witness, 1, 2),
                    AgentActionProgress(true, true, true), info("A")), 200)
            }
        }
        val owner = installResponseApi(api, store)
        val controller = Robolectric.buildActivity(AgentControlActivity::class.java,
            addressed(owner, AgentControlActivity.intent(app, address))).setup()
        try {
            val activity = controller.get()
            fun ready(id: Int) = activity.findViewById<Button>(id)?.isEnabled == true
            fun tap(id: Int) {
                drainUntil("Enabled " + activity.resources.getResourceEntryName(id)) { ready(id) }
                assertTrue(activity.findViewById<Button>(id).performClick())
            }
            fun dispatch(id: Int, expected: NamedAgentAction) {
                val count = actions.size
                tap(id)
                drainUntil("Settlement of " + expected.verb) {
                    actions.size == count + 1 && ready(R.id.agent_control_refresh) && activity.findViewById<Button>(id) == null
                }
                assertEquals(expected, actions.last())
                tap(R.id.agent_control_refresh)
                drainUntil("Fresh control after " + expected.verb) { ready(R.id.agent_control_input) }
            }
            drainUntil("Writable shell") { ready(R.id.agent_control_start) }
            activity.findViewById<EditText>(R.id.agent_control_name).setText("named")
            val kinds = activity.findViewById<android.widget.Spinner>(R.id.agent_control_kind)
            assertEquals(NAMED_AGENT_KINDS, (0 until kinds.count).map { kinds.getItemAtPosition(it) })
            kinds.setSelection(NAMED_AGENT_KINDS.indexOf("codex"))
            activity.findViewById<EditText>(R.id.agent_control_args).setText("alpha\n\nbeta")
            dispatch(R.id.agent_control_start, NamedAgentAction.Start("named", "codex", listOf("alpha", "beta")))
            fun expectText(value: String) = drainUntil(value) {
                val matches = arrayListOf<android.view.View>()
                activity.window.decorView.findViewsWithText(matches, value, android.view.View.FIND_VIEWS_WITH_TEXT)
                matches.isNotEmpty()
            }
            tap(R.id.agent_control_explain)
            expectText("fixture manifest")
            tap(R.id.agent_control_census)
            expectText(activity.getString(R.string.agent_control_identity, "second", "codex", "idle"))
            activity.findViewById<EditText>(R.id.agent_control_name).setText("review")
            dispatch(R.id.agent_control_rename, NamedAgentAction.Rename("review"))
            dispatch(R.id.agent_control_focus, NamedAgentAction.Focus)
            activity.findViewById<EditText>(R.id.agent_control_keys).setText("Tab, Enter")
            dispatch(R.id.agent_control_send_keys, NamedAgentAction.Keys(listOf("Tab", "Enter")))
            activity.findViewById<EditText>(R.id.agent_control_prompt_text).setText("fixture")
            activity.findViewById<EditText>(R.id.agent_control_keys).setText("Enter")
            dispatch(R.id.agent_control_input, NamedAgentAction.Input("fixture", listOf("Enter")))
            tap(R.id.agent_control_open_waits)
            val launched = shadowOf(activity).nextStartedActivity
            assertEquals(WaitsActivity::class.java.name, launched.component?.className)
            val next = (ServerNavigationEnvelope.fromIntent(launched) as NavigationDecodeResult.Valid).envelope
            assertEquals(owner.serverId, next.serverId)
            assertEquals(NavigationTargetKind.WAIT, next.target.kind)
            assertEquals(address.paneId, next.target.subjectId)
            assertEquals(5, actions.size)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun actualNativePromptKeepsUnknownAcrossRecreationWithoutReplayAndStoppedPrivateCopiesAreWiped() {
        val store = EncryptedConnectionStore(app, AgentFixtureCipher(), Json, app.container.originValidator, app.getSharedPreferences("agent-ui-connection-${UUID.randomUUID()}", Context.MODE_PRIVATE))
        val posts = AtomicInteger()
        val receipts = AtomicInteger()
        val postedId = AtomicReference<String>()
        val original = Connection(CollieOrigin("https://agent.fixture/"), "A", "fixture-token"); store.save(original)
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse(capabilities = mapOf("agentAutomation" to true, "agentWaits" to true)), control = ControlCapabilityResponse(mapOf("controlOperations" to true))), 200)
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(SnapshotResponse("fixture", device = DeviceAuthorization(true, "fixture", true), agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
            override suspend fun namedAgentControl(connection: Connection, address: PaneAddress) = ApiResult.Success(AgentAutomationResponse(true, 1, info(connection.label), "c".repeat(64)), 200)
            override suspend fun namedAgentRead(connection: Connection, address: PaneAddress, source: String, lines: Int) = ApiResult.Success(NamedAgentReadResponse(true, 1, address.paneId, "terminal-${connection.label}", "> ready", false), 200)
            override suspend fun namedAgentAction(connection: Connection, address: PaneAddress, id: String, witness: String, action: NamedAgentAction, expectedText: String?): ApiResult<AgentActionResponse> { assertEquals("> ready", expectedText); assertEquals(NamedAgentAction.Prompt("private original draft", listOf("idle", "done")), action); postedId.set(id); posts.incrementAndGet(); return ApiResult.Failure(ApiFailure.Network("owned lost response")) }
            override suspend fun controlOperation(connection: Connection, scope: Scope, requestId: String): ApiResult<ControlOperationResponse> {
                assertEquals(postedId.get(), requestId)
                receipts.incrementAndGet()
                return ApiResult.Failure(ApiFailure.Network("No authoritative receipt"))
            }
        }
        val owner = installResponseApi(api, store)
        val activityIntent = addressed(owner, AgentControlActivity.intent(app, address))
        var controller = Robolectric.buildActivity(AgentControlActivity::class.java, activityIntent).setup()
        try {
            drainUntil("actual native prompt enabled") { controller.get().findViewById<Button>(R.id.agent_control_prompt)?.isEnabled == true }
            val draft = controller.get().findViewById<EditText>(R.id.agent_control_prompt_text); draft.setText("private original draft"); assertFalse(draft.isSaveEnabled)
            val wait = controller.get().findViewById<android.widget.CheckBox>(R.id.agent_control_prompt_wait)
            wait.performClick()
            assertTrue(wait.isChecked)
            controller.get().findViewById<Button>(R.id.agent_control_prompt).performClick()
            drainUntil("single delivered unknown shown") { controller.get().findViewById<Button>(R.id.agent_control_reconcile) != null }
            assertEquals(1, posts.get()); val saved = Bundle(); controller.saveInstanceState(saved).pause().stop(); assertNull(controller.get().findViewById<EditText>(R.id.agent_control_prompt_text)); assertFalse(saved.toString().contains("private original draft")); controller.destroy()
            controller = Robolectric.buildActivity(AgentControlActivity::class.java, activityIntent).create(saved).start().resume().visible()
            drainUntil("retained opaque unknown after actual recreation") { controller.get().findViewById<Button>(R.id.agent_control_reconcile) != null }
            assertEquals(1, posts.get()); assertNull(controller.get().findViewById<EditText>(R.id.agent_control_prompt_text))
            val activity = controller.get()
            assertTrue(activity.findViewById<Button>(R.id.agent_control_reconcile).performClick())
            drainUntil("Unknown retained after failed receipt") {
                receipts.get() == 1 && activity.findViewById<Button>(R.id.agent_control_abandon)?.isEnabled == true
            }
            assertFalse(activity.findViewById<Button>(R.id.agent_control_clear_history).isEnabled)
            assertTrue(activity.findViewById<Button>(R.id.agent_control_abandon).performClick())
            val warning = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(warning.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick())
            drainUntil("Explicit abandonment restores local history controls") {
                activity.findViewById<Button>(R.id.agent_control_clear_history)?.isEnabled == true
            }
            assertNull(activity.findViewById<Button>(R.id.agent_control_reconcile))
            val clear = activity.findViewById<Button>(R.id.agent_control_clear_history)
            assertTrue(clear.performClick())
            drainUntil("History cleared") { activity.findViewById<Button>(R.id.agent_control_clear_history) !== clear }
            assertEquals(1, posts.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }
    @Test fun retainedOldNativeReadCannotPublishAfterIdleCommittedReplacementAndFreshRefreshRemainsPositive() {
        val store = EncryptedConnectionStore(app, AgentFixtureCipher(), Json, app.container.originValidator, app.getSharedPreferences("agent-ui-connection-${UUID.randomUUID()}", Context.MODE_PRIVATE));
        store.save(Connection(CollieOrigin("https://agent.fixture/"), "A", "same-fixture-token"))
        val old = CompletableDeferred<ApiResult<AgentAutomationResponse>>(); val entered = AtomicInteger(); val currentReads = AtomicInteger()
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse(capabilities = mapOf("agentAutomation" to true))), 200)
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(SnapshotResponse("fixture", device = DeviceAuthorization(true, "fixture", false), agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
            override suspend fun namedAgentControl(connection: Connection, address: PaneAddress): ApiResult<AgentAutomationResponse> = if (connection.label == "A") { entered.incrementAndGet(); old.await() } else { currentReads.incrementAndGet(); ApiResult.Success(AgentAutomationResponse(true, 1, info("B"), "d".repeat(64)), 200) }
            override suspend fun namedAgentRead(connection: Connection, address: PaneAddress, source: String, lines: Int) = ApiResult.Success(NamedAgentReadResponse(true, 1, address.paneId, "terminal-B", "fresh current only", false), 200)
        }
        val owner = installResponseApi(api, store)
        val activityIntent = addressed(owner, AgentControlActivity.intent(app, address))
        val controller = Robolectric.buildActivity(AgentControlActivity::class.java, activityIntent).setup()
        // Last listener is registered before clear/save can snapshot the observer iterator.
        try {
            drainUntil("held original actual read") { entered.get() == 1 }
            val replacement = Connection(CollieOrigin("https://agent.fixture/"), "B", "same-fixture-token")
            val replacementResult = AtomicReference<com.lateapex.collie.data.SavedCredentialReplacementResult?>()
            val replacementFinished = java.util.concurrent.CountDownLatch(1)
            Thread {
                try { replacementResult.set(owner.replaceCredential(replacement)) }
                finally { replacementFinished.countDown() }
            }.start()
            drainUntil("real committed credential replacement and old-view ACK") { replacementFinished.count == 0L }
            val successorResult = requireNotNull(replacementResult.get())
            val successor = LegacyFixtureDependencies.captureCommittedSuccessor(app.container, owner, successorResult, replacement, api)
            old.complete(ApiResult.Success(AgentAutomationResponse(true, 1, info("A"), "c".repeat(64)), 200)); shadowOf(Looper.getMainLooper()).idle()
            assertNull(controller.get().findViewById<EditText>(R.id.agent_control_prompt_text)); assertEquals(0, currentReads.get())
            // The original fixed destination remains refused even on a deliberate refresh.
            drainUntil("actual deliberate refresh visible") { controller.get().findViewById<Button>(R.id.agent_control_refresh) != null }
            controller.get().findViewById<Button>(R.id.agent_control_refresh).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, currentReads.get())
            assertNull(controller.get().findViewById<EditText>(R.id.agent_control_prompt_text)) // independent write factor remains false
            // A deliberate new destination may capture B and exercise its positive read path.
            val successorIntent = addressed(successor, AgentControlActivity.intent(app, address))
            val fresh = Robolectric.buildActivity(AgentControlActivity::class.java, successorIntent)
                .create().start().resume()
            try {
                val freshDestination = ActivityServerDestination.retain(fresh.get(), app.container)
                assertTrue("successor Activity resolves its explicit committed destination", freshDestination.available)
                assertEquals(successor.credentialIncarnation, freshDestination.credentialIncarnation)
                drainUntil("fresh current read positive") { currentReads.get() == 1 && fresh.get().findViewById<Button>(R.id.agent_control_explain) != null }
                assertNull(fresh.get().findViewById<EditText>(R.id.agent_control_prompt_text))
            } finally { fresh.pause().stop().destroy() }
        } finally {
            old.cancel(); controller.pause().stop().destroy()

        }
    }
    @Test fun actualWaitsRotationPollsOnlyTheOriginalOpaqueIdAndCancelDoesNotDeliverOrRestartWork() =
        verifyWaitRotation(NamedAgentWait.Lifecycle(listOf("done")))

    @Test fun outputWaitCarriesSelectedSourcePatternAndTimeoutButNoDraftAcrossRotation() =
        verifyWaitRotation(NamedAgentWait.Output("recent_unwrapped", "ready.*", regex = true))

    private fun verifyWaitRotation(expected: NamedAgentWait) {
        val store = EncryptedConnectionStore(app, AgentFixtureCipher(), Json, app.container.originValidator, app.getSharedPreferences("agent-waits-connection-${UUID.randomUUID()}", Context.MODE_PRIVATE));
        store.save(Connection(CollieOrigin("https://agent.fixture/"), "A", "fixture-token"))
        val starts = AtomicInteger(); val polls = AtomicInteger(); val cancellations = AtomicInteger(); var originalId: String? = null
        val held = CompletableDeferred<ApiResult<AgentWaitResponse>>()
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse(capabilities = mapOf("agentAutomation" to true, "agentWaits" to true))), 200)
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(SnapshotResponse("fixture", device = DeviceAuthorization(true, "fixture", false), agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
            override suspend fun namedAgentControl(connection: Connection, address: PaneAddress) = ApiResult.Success(AgentAutomationResponse(true, 1, info("A"), "c".repeat(64)), 200)
            override suspend fun namedAgentRead(connection: Connection, address: PaneAddress, source: String, lines: Int) = ApiResult.Success(NamedAgentReadResponse(true, 1, address.paneId, "terminal-A", "owned text", false), 200)
            override suspend fun startAgentWait(connection: Connection, address: PaneAddress, id: String, witness: String, condition: NamedAgentWait, timeoutMs: Int): ApiResult<AgentWaitResponse> {
                starts.incrementAndGet(); originalId = id; assertEquals(expected, condition); assertEquals(45_000, timeoutMs); assertEquals("c".repeat(64), witness)
                return ApiResult.Success(AgentWaitResponse(true, AgentWaitRecord(1, id, address.paneId, "pending", null, System.currentTimeMillis() + timeoutMs, null)), 202)
            }
            override suspend fun agentWait(connection: Connection, address: PaneAddress, id: String, cancel: Boolean): ApiResult<AgentWaitResponse> {
                assertEquals(originalId, id)
                if (cancel) { cancellations.incrementAndGet(); return ApiResult.Success(AgentWaitResponse(true, AgentWaitRecord(1, id, address.paneId, "cancelled", null, System.currentTimeMillis() + 1000, null)), 200) }
                polls.incrementAndGet(); return held.await()
            }
            override suspend fun namedAgentAction(connection: Connection, address: PaneAddress, id: String, witness: String, action: NamedAgentAction, expectedText: String?): ApiResult<AgentActionResponse> = throw AssertionError("observation never dispatches delivered agent work")
        }
        val owner = installResponseApi(api, store)
        val activityIntent = addressed(owner, WaitsActivity.intent(app, address))
        var controller = Robolectric.buildActivity(WaitsActivity::class.java, activityIntent).setup()
        try {
            drainUntil("actual native waits form") { controller.get().findViewById<Button>(R.id.agent_waits_start) != null }
            val form = controller.get()
            val seconds = form.findViewById<EditText>(R.id.agent_waits_seconds)
            seconds.setText("301")
            assertTrue(form.findViewById<Button>(R.id.agent_waits_start).performClick())
            assertEquals(0, starts.get())
            seconds.setText("45")
            if (expected is NamedAgentWait.Output) {
                form.findViewById<android.widget.Spinner>(R.id.agent_waits_mode).setSelection(1)
                form.findViewById<android.widget.Spinner>(R.id.agent_waits_source).setSelection(2)
                form.findViewById<EditText>(R.id.agent_waits_pattern).setText(expected.pattern)
                val regex = form.findViewById<android.widget.CheckBox>(R.id.agent_waits_regex)
                regex.performClick()
                assertTrue(regex.isChecked)
            } else form.findViewById<android.widget.Spinner>(R.id.agent_waits_status).setSelection(3)
            controller.get().findViewById<Button>(R.id.agent_waits_start).performClick(); drainUntil("original wait GET entered") { polls.get() == 1 }; assertEquals(1, starts.get())
            val saved = Bundle(); controller.saveInstanceState(saved).pause().stop().destroy(); assertFalse(saved.toString().contains("owned text")); assertNotNull(saved.getString("agent.wait.id")); assertFalse(saved.toString().contains("ready.*"))
            controller = Robolectric.buildActivity(WaitsActivity::class.java, activityIntent).create(saved).start().resume().visible()
            drainUntil("same saved observer polled without restart") { polls.get() == 2 && controller.get().findViewById<Button>(R.id.agent_waits_cancel) != null }; assertEquals(1, starts.get())
            controller.get().findViewById<Button>(R.id.agent_waits_cancel).performClick(); drainUntil("actual observer cancellation") { cancellations.get() == 1 }; assertEquals(1, starts.get())
        } finally {
            held.cancel(); controller.pause().stop().destroy()

        }
    }

    @Test fun actualMovedWaitSurvivesOriginalSlotLossAndRotationWithoutDestinationActionsOrFreshWait() {
        val store = EncryptedConnectionStore(app, AgentFixtureCipher(), Json, app.container.originValidator, app.getSharedPreferences("agent-move-connection-${UUID.randomUUID()}", Context.MODE_PRIVATE))
        store.save(Connection(CollieOrigin("https://agent.fixture/"), "A", "fixture-token"))
        val starts = AtomicInteger(); val polls = AtomicInteger(); val effects = AtomicInteger(); var moved = false; var originalId: String? = null
        val held = CompletableDeferred<ApiResult<AgentWaitResponse>>()
        val original = info("A"); val destination = original.copy(paneId = "w1:p2", tabId = "w1:t2")
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse(capabilities = mapOf("agentAutomation" to true, "agentWaits" to true))), 200)
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(SnapshotResponse("fixture", device = DeviceAuthorization(true, "fixture", false), agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
            override suspend fun namedAgentControl(connection: Connection, address: PaneAddress): ApiResult<AgentAutomationResponse> {
                assertEquals("w1:p1", address.paneId)
                return if (moved) ApiResult.Failure(ApiFailure.Http(404, "owned old slot absent", null)) else ApiResult.Success(AgentAutomationResponse(true, 1, original, "c".repeat(64)), 200)
            }
            override suspend fun namedAgentRead(connection: Connection, address: PaneAddress, source: String, lines: Int) = ApiResult.Success(NamedAgentReadResponse(true, 1, address.paneId, original.terminalId, "owned original text", false), 200)
            override suspend fun startAgentWait(connection: Connection, address: PaneAddress, id: String, witness: String, condition: NamedAgentWait, timeoutMs: Int): ApiResult<AgentWaitResponse> {
                assertEquals(NamedAgentWait.Event("pane-moved", "w1:p1"), condition); assertEquals("c".repeat(64), witness); starts.incrementAndGet(); originalId = id
                return ApiResult.Success(AgentWaitResponse(true, AgentWaitRecord(1, id, address.paneId, "pending", null, System.currentTimeMillis() + timeoutMs, null)), 202)
            }
            override suspend fun agentWait(connection: Connection, address: PaneAddress, id: String, cancel: Boolean): ApiResult<AgentWaitResponse> {
                assertEquals(originalId, id); assertEquals("w1:p1", address.paneId); assertFalse(cancel); polls.incrementAndGet(); return held.await()
            }
            override suspend fun namedAgentAction(connection: Connection, address: PaneAddress, id: String, witness: String, action: NamedAgentAction, expectedText: String?): ApiResult<AgentActionResponse> { effects.incrementAndGet(); throw AssertionError("moved metadata cannot grant an action") }
        }
        val owner = installResponseApi(api, store)
        val activityIntent = addressed(owner, WaitsActivity.intent(app, address))
        var controller = Robolectric.buildActivity(WaitsActivity::class.java, activityIntent).setup()
        try {
            drainUntil("actual original observer form") { controller.get().findViewById<Button>(R.id.agent_waits_start) != null }
            controller.get().findViewById<android.widget.Spinner>(R.id.agent_waits_mode).setSelection(2)
            controller.get().findViewById<android.widget.Spinner>(R.id.agent_waits_event).setSelection(AGENT_WAIT_EVENTS.indexOf("pane-moved"))
            val retainedStart = controller.get().findViewById<Button>(R.id.agent_waits_start); retainedStart.performClick()
            drainUntil("original opaque poll entered") { polls.get() == 1 }; assertEquals(1, starts.get())
            moved = true; val saved = Bundle(); controller.saveInstanceState(saved).pause().stop().destroy()
            assertEquals(originalId, saved.getString("agent.wait.id")); assertFalse(saved.toString().contains("owned original text")); assertFalse(saved.toString().contains("fixture-token"))
            controller = Robolectric.buildActivity(WaitsActivity::class.java, activityIntent).create(saved).start().resume().visible()
            drainUntil("same original opaque ID after old slot loss") { polls.get() == 2 }; assertEquals(1, starts.get())
            held.complete(ApiResult.Success(AgentWaitResponse(true, AgentWaitRecord(1, originalId!!, address.paneId, "matched", null, System.currentTimeMillis() + 1000,
                AgentWaitResult(kind = "event", event = "pane-moved", targetId = "w1:p2", status = null, move = AgentObservedMove("w1:p1", "w1", "w1:t1", destination, "c".repeat(64))))), 200))
            drainUntil("actual neutral moved result drawn") {
                val root = controller.get().window.decorView
                fun contains(view: android.view.View): Boolean = (view is android.widget.TextView && view.text.toString().contains("Observed event: pane-moved · w1:p2")) || (view is android.view.ViewGroup && (0 until view.childCount).any { contains(view.getChildAt(it)) })
                contains(root)
            }
            assertNull(controller.get().findViewById<Button>(R.id.agent_waits_start)); assertNull(controller.get().findViewById<Button>(R.id.agent_control_prompt)); assertNull(controller.get().findViewById<EditText>(R.id.agent_control_prompt_text))
            retainedStart.performClick(); shadowOf(Looper.getMainLooper()).idle(); assertEquals(1, starts.get()); assertEquals(0, effects.get())
            assertNull(org.robolectric.Shadows.shadowOf(controller.get()).nextStartedActivity)
        } finally {
            held.cancel(); controller.pause().stop().destroy()

        }
    }
    @Test fun actualClosedAndDetectedWaitsKeepOriginalOpaqueIdAcrossRotationWithoutGrantingNewActions() {
        var firstEvent = true
        for (event in listOf("pane-closed", "pane-exited", "tab-closed", "workspace-closed", "agent-detected")) {
        if (!firstEvent) {
            // Each event gets its own committed saved owner. The fixture deliberately refuses to
            // retarget a captured owner when the next iteration creates a different Connection.
            activityDestinations.close()
            activityDestinations = LegacyActivityFixture(app)
        }
        firstEvent = false
        val target = if (event.startsWith("workspace-")) "w1" else if (event.startsWith("tab-")) "w1:t1" else "w1:p1"
        val store = EncryptedConnectionStore(app, AgentFixtureCipher(), Json, app.container.originValidator, app.getSharedPreferences("agent-move-connection-${UUID.randomUUID()}", Context.MODE_PRIVATE))
        store.save(Connection(CollieOrigin("https://agent.fixture/"), "A", "fixture-token"))
        val starts = AtomicInteger(); val polls = AtomicInteger(); val effects = AtomicInteger(); var moved = false; var originalId: String? = null
        val held = CompletableDeferred<ApiResult<AgentWaitResponse>>()
        val original = info("A"); val destination = original.copy(agent = "claude", sessionIdentity = "d".repeat(64))
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse(capabilities = mapOf("agentAutomation" to true, "agentWaits" to true))), 200)
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(SnapshotResponse("fixture", device = DeviceAuthorization(true, "fixture", false), agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
            override suspend fun namedAgentControl(connection: Connection, address: PaneAddress): ApiResult<AgentAutomationResponse> {
                assertEquals("w1:p1", address.paneId)
                return if (moved) ApiResult.Failure(ApiFailure.Http(404, "owned old slot absent", null)) else ApiResult.Success(AgentAutomationResponse(true, 1, original, "c".repeat(64)), 200)
            }
            override suspend fun namedAgentRead(connection: Connection, address: PaneAddress, source: String, lines: Int) = ApiResult.Success(NamedAgentReadResponse(true, 1, address.paneId, original.terminalId, "owned original text", false), 200)
            override suspend fun startAgentWait(connection: Connection, address: PaneAddress, id: String, witness: String, condition: NamedAgentWait, timeoutMs: Int): ApiResult<AgentWaitResponse> {
                assertEquals(NamedAgentWait.Event(event, target), condition); assertEquals("c".repeat(64), witness); starts.incrementAndGet(); originalId = id
                return ApiResult.Success(AgentWaitResponse(true, AgentWaitRecord(1, id, address.paneId, "pending", null, System.currentTimeMillis() + timeoutMs, null)), 202)
            }
            override suspend fun agentWait(connection: Connection, address: PaneAddress, id: String, cancel: Boolean): ApiResult<AgentWaitResponse> {
                assertEquals(originalId, id); assertEquals("w1:p1", address.paneId); assertFalse(cancel); polls.incrementAndGet(); return held.await()
            }
            override suspend fun namedAgentAction(connection: Connection, address: PaneAddress, id: String, witness: String, action: NamedAgentAction, expectedText: String?): ApiResult<AgentActionResponse> { effects.incrementAndGet(); throw AssertionError("moved metadata cannot grant an action") }
        }
        val owner = installResponseApi(api, store)
        val activityIntent = addressed(owner, WaitsActivity.intent(app, address))
        var controller = Robolectric.buildActivity(WaitsActivity::class.java, activityIntent).setup()
        try {
            drainUntil("actual original observer form") { controller.get().findViewById<Button>(R.id.agent_waits_start) != null }
            controller.get().findViewById<android.widget.Spinner>(R.id.agent_waits_mode).setSelection(2)
            controller.get().findViewById<android.widget.Spinner>(R.id.agent_waits_event).setSelection(AGENT_WAIT_EVENTS.indexOf(event))
            val retainedStart = controller.get().findViewById<Button>(R.id.agent_waits_start); retainedStart.performClick()
            drainUntil("original opaque poll entered") { polls.get() == 1 }; assertEquals(1, starts.get())
            moved = true; val saved = Bundle(); controller.saveInstanceState(saved).pause().stop().destroy()
            assertEquals(originalId, saved.getString("agent.wait.id")); assertFalse(saved.toString().contains("owned original text")); assertFalse(saved.toString().contains("fixture-token"))
            controller = Robolectric.buildActivity(WaitsActivity::class.java, activityIntent).create(saved).start().resume().visible()
            drainUntil("same original opaque ID after old slot loss") { polls.get() == 2 }; assertEquals(1, starts.get())
            held.complete(ApiResult.Success(AgentWaitResponse(true, AgentWaitRecord(1, originalId!!, address.paneId, "matched", null, System.currentTimeMillis() + 1000,
                AgentWaitResult(kind = "event", event = event, targetId = target, status = null, transition = AgentObservedTransition(event, "w1:p1", "w1", "w1:t1", original.terminalId, if (event == "agent-detected") destination else null, "c".repeat(64))))), 200))
            drainUntil("actual neutral moved result drawn") {
                val root = controller.get().window.decorView
                fun contains(view: android.view.View): Boolean = (view is android.widget.TextView && view.text.toString().contains("Observed event: $event · $target")) || (view is android.view.ViewGroup && (0 until view.childCount).any { contains(view.getChildAt(it)) })
                contains(root)
            }
            assertNull(controller.get().findViewById<Button>(R.id.agent_waits_start)); assertNull(controller.get().findViewById<Button>(R.id.agent_control_prompt)); assertNull(controller.get().findViewById<EditText>(R.id.agent_control_prompt_text))
            retainedStart.performClick(); shadowOf(Looper.getMainLooper()).idle(); assertEquals(1, starts.get()); assertEquals(0, effects.get())
            assertNull(org.robolectric.Shadows.shadowOf(controller.get()).nextStartedActivity)
        } finally {
            held.cancel(); controller.pause().stop().destroy()

        }
        }
    }
}
