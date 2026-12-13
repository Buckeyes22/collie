package com.lateapex.collie.ui

import android.content.Context
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ConnectionStore
import com.lateapex.collie.data.PaneLayoutIntent
import com.lateapex.collie.data.PaneLayoutIntentOwner
import com.lateapex.collie.data.PaneLayoutIntentStore
import com.lateapex.collie.data.PaneTransferIntent
import com.lateapex.collie.data.PaneTransferLayout
import com.lateapex.collie.data.PaneTransferLayoutCell
import com.lateapex.collie.data.PaneTransferMember
import com.lateapex.collie.data.PaneTransferOwner
import com.lateapex.collie.data.PaneTransferRecipeStep
import com.lateapex.collie.data.PaneTransferStepResult
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.SecretCipher
import com.lateapex.collie.data.savedServerCustodyRoute
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class TabTransferActivityTest {
    private lateinit var legacyActivityFixture: LegacyActivityFixture

    @Before fun setUpActivityRouting() {
        legacyActivityFixture = LegacyActivityFixture(ApplicationProvider.getApplicationContext())
    }

    @After fun tearDownActivityRouting() {
        legacyActivityFixture.close()
    }

    @Test fun ownerScopedWholeTabProgressScreenIsReachableAndFailsClosedWithoutAnActor() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val scope = Scope(host = "host-a", session = "session-a")
        val activity = Robolectric.buildActivity(
            TabTransferActivity::class.java,
            TabTransferActivity.intent(context, scope, "tab-a", "workspace-a"),
        ).create().start().resume().get()
        shadowOf(activity.mainLooper).idle()

        val content = activity.findViewById<FrameLayout>(android.R.id.content)
        val root = (content.getChildAt(0) as ScrollView).getChildAt(0) as LinearLayout
        val title = root.getChildAt(0) as TextView
        val owner = ActivityServerDestination.retain(activity, (activity.application as CollieApplication).container).ownerDisplayName
        assertEquals("${activity.getString(R.string.tab_transfer_title)} · $owner", title.text)
        val controls = root.getChildAt(2) as LinearLayout
        val firstControl = (controls.getChildAt(0) as LinearLayout).getChildAt(0) as Button
        assertTrue(firstControl.minimumHeight >= activity.resources.getDimensionPixelSize(R.dimen.collie_touch_target))
        assertEquals(activity.getString(R.string.tab_transfer_unavailable), (root.getChildAt(1) as TextView).text)
        assertEquals(0, (root.getChildAt(3) as LinearLayout).childCount)
        activity.finish()
        shadowOf(activity.mainLooper).idle()
    }

    @Test fun supportedCurrentOwnerGetsTheAccessibleTransferExplanation() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val scope = Scope(host = "host-a", session = "session-a")
        val fixtureConnection = Connection(CollieOrigin("https://transfer-help.test/"), "fixture", "fixture-token")
        val connections = object : ConnectionStore {
            override val connection = MutableStateFlow<Connection?>(fixtureConnection)
            override fun save(connection: Connection) { this.connection.value = connection }
            override fun clear() { connection.value = null }
        }
        val fixtureSnapshot = SnapshotResponse("connected", ControlAuthority("lead", "epoch-help"), DeviceAuthorization(false, null, true),
            agents = emptyList(), shellPanes = emptyList(),
            workspaces = listOf(WorkspaceSummary("workspace-a", 1, "Source", true, "tab-a", 1, 1, host = "host-a")),
            tabs = listOf(TabSummary("tab-a", "workspace-a", 1, "Source", true, 0, "host-a")), ts = 1)
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(
                mux = MuxConfigResponse("herdr", mapOf("paneLayout" to true, "paneMove" to true, "tabTransfer" to true)),
                control = ControlCapabilityResponse(mapOf("controlOperations" to true))), 200)
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(fixtureSnapshot, 200)
        }
        val responseFixture = CollieRepository(api, connections, app.container.originValidator)
        legacyActivityFixture.installRepository(responseFixture)
        responseFixture.dispose()
        try {
            val controller = Robolectric.buildActivity(TabTransferActivity::class.java,
                TabTransferActivity.intent(app, scope, "tab-a", "workspace-a")).create()
            val activity = controller.get()
            val repository = LegacyFixtureDependencies.activityBoundRepository(app.container, legacyActivityFixture.owner, activity)
            val originalActor = requireNotNull(repository.readContext(scope))
            runBlocking { assertTrue(repository.snapshot(scope, originalActor) is ApiResult.Success) }
            controller.start().resume()
            shadowOf(activity.mainLooper).idle()
            val content = activity.findViewById<FrameLayout>(android.R.id.content)
            val root = (content.getChildAt(0) as ScrollView).getChildAt(0) as LinearLayout
            val rows = root.getChildAt(3) as LinearLayout
            assertEquals(1, rows.childCount)
            val explanation = rows.getChildAt(0) as TextView
            assertEquals(activity.getString(R.string.tab_transfer_description), explanation.text)
            assertEquals(explanation.text, explanation.contentDescription)
            val controls = root.getChildAt(2) as LinearLayout
            assertTrue(((controls.getChildAt(0) as LinearLayout).getChildAt(0)).isEnabled)
            fun tap(resource: Int) {
                descendants(root).filterIsInstance<Button>().single { it.text == activity.getString(resource) }.performClick()
                shadowOf(activity.mainLooper).idle()
            }
            tap(R.string.tab_transfer_new_tab)
            assertEquals(activity.getString(R.string.tab_transfer_no_other_workspace), (root.getChildAt(1) as TextView).text)
            for (invalid in listOf("   ", "a".repeat(129), "one\ntwo")) {
                tap(R.string.tab_transfer_new_workspace)
                val form = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                descendants(form.window!!.decorView).filterIsInstance<android.widget.EditText>().single().setText(invalid)
                form.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
                shadowOf(activity.mainLooper).idle()
                assertEquals(activity.getString(R.string.tab_transfer_workspace_name_invalid), (root.getChildAt(1) as TextView).text)
            }
            tap(R.string.tab_transfer_new_workspace)
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            descendants(dialog.window!!.decorView).filterIsInstance<android.widget.EditText>().single().setText("Research")
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(activity.mainLooper).idle()
            assertEquals(activity.getString(R.string.tab_transfer_source_missing), (root.getChildAt(1) as TextView).text)
            controller.pause().stop().destroy()
        } finally {
        }
    }

    @Test fun newWorkspacePlanKeepsTrimmedNameAndWaitsForMoveConfirmation() = checkFirstPlan(true)

    @Test fun newTabPlanUsesSelectedWorkspaceAndWaitsForMoveConfirmation() = checkFirstPlan(false)

    private fun checkFirstPlan(newWorkspace: Boolean) {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val scope = Scope(host = "host-a", session = "session-a")
        val rect = LayoutRect(0, 0, 80, 24)
        val layout = LayoutSnapshot("space-a", "tab-a", false, rect, "pane-a",
            listOf(LayoutPane("pane-a", true, rect)), emptyList())
        val defaultLabel = app.getString(R.string.tab_transfer_default_label)
        val destination = if (newWorkspace) PaneTransferDestinationDto("new_workspace", label = "Research", tabLabel = defaultLabel)
            else PaneTransferDestinationDto("new_tab", workspaceId = "space-b", label = defaultLabel)
        val plans = mutableListOf<kotlinx.serialization.json.JsonObject>()
        val api = object : CollieApi by UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(
                mux = MuxConfigResponse("herdr", mapOf("paneLayout" to true, "paneMove" to true, "tabTransfer" to true)),
                control = ControlCapabilityResponse(mapOf("controlOperations" to true))), 200)
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(
                SnapshotResponse("connected", ControlAuthority("lead", "epoch-1"), DeviceAuthorization(false, null, true),
                    agents = listOf(testPane("pane-a", "space-a", "tab-a")), shellPanes = emptyList(),
                    workspaces = listOf(WorkspaceSummary("space-a", 1, "Source", true, "tab-a", 1, 1, host = "host-a"),
                        WorkspaceSummary("space-b", 2, "Destination", false, "tab-b", 1, 0, host = "host-a")),
                    tabs = listOf(TabSummary("tab-a", "space-a", 1, "Source", true, 1, "host-a")),
                    ts = System.currentTimeMillis()), 200)
            override suspend fun paneLayout(connection: Connection, address: PaneAddress) =
                ApiResult.Success(PaneLayoutReadResponse(true, PaneLayoutRead("layout", layout)), 200)
            override suspend fun planTabTransfer(connection: Connection, scope: Scope, tabId: String, body: kotlinx.serialization.json.JsonObject): ApiResult<PaneTransferPlanResponse> {
                plans += body
                return ApiResult.Success(PaneTransferPlanResponse(true, 1,
                    PaneTransferSourceDto("space-a", "tab-a", layout, listOf(PaneTransferMemberDto("pane-a", "a".repeat(64)))),
                    destination, emptyList(), PaneTransferEffectsDto(true, true, true, true, false, true, true, true)), 200)
            }
        }
        val owner = LegacyFixtureDependencies.captureOwner(app.container,
            Connection(CollieOrigin("https://transfer-plan.fixture/"), "fixture", "fixture-token"), api)
        val intent = owner.envelope(NavigationTarget(NavigationTargetKind.TAB, scope, workspaceId = "space-a", tabId = "tab-a"))
            .putOn(TabTransferActivity.intent(app, scope, "tab-a", "space-a"))
        val controller = Robolectric.buildActivity(TabTransferActivity::class.java, intent).create()
        val activity = controller.get()
        val repository = LegacyFixtureDependencies.activityBoundRepository(app.container, owner, activity)
        val actor = requireNotNull(repository.readContext(scope))
        runBlocking { assertTrue(repository.snapshot(scope, actor) is ApiResult.Success) }
        controller.start().resume()
        try {
            fun button(id: Int) = descendants(activity.window.decorView).filterIsInstance<Button>()
                .single { it.text == activity.getString(id) }
            shadowOf(activity.mainLooper).idle()
            button(if (newWorkspace) R.string.tab_transfer_new_workspace else R.string.tab_transfer_new_tab).performClick()
            shadowOf(activity.mainLooper).idle()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            if (newWorkspace) {
                descendants(dialog.window!!.decorView).filterIsInstance<android.widget.EditText>().single().setText(" Research ")
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            } else {
                assertEquals("Destination", dialog.listView.adapter.getItem(0))
                dialog.listView.performItemClick(null, 0, 0L)
            }
            shadowOf(activity.mainLooper).idle()
            assertEquals(buildJsonObject {
                put("destination", buildJsonObject {
                    put("type", destination.type)
                    put("label", requireNotNull(destination.label))
                    if (newWorkspace) put("tabLabel", defaultLabel) else put("workspaceId", "space-b")
                })
                put("recipe", buildJsonArray {})
            }, plans.single())
            val transferOwner = PaneTransferOwner.from(actor, "space-a", "tab-a", actor.savedServerCustodyRoute())
            val saved = requireNotNull(app.container.paneLayoutIntentStore.transfer(transferOwner))
            assertEquals(destination.type, saved.destinationType)
            assertEquals("ready", saved.state)
            assertTrue(saved.activeChild == null && saved.mappings.isEmpty())
            assertTrue(button(R.string.tab_transfer_move_next).isEnabled)
        } finally {
            controller.pause().stop().destroy()
            owner.remove()
        }
    }

    @Test fun recoveredSecondStepOffersReceiptLookupAndNeverReplaysOnActivityRecreation() = checkRecovery(false)

    @Test fun cancelThenConfirmNextMovePreservesUnknownRequestForReadOnlyLookup() = checkRecovery(true)

    private fun checkRecovery(viaControls: Boolean) {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val scope = Scope(host = "host-a", session = "session-a")
        val fixtureConnection = Connection(CollieOrigin("https://transfer.test/"), "fixture", "fixture-token")
        val connections = object : ConnectionStore {
            override val connection = MutableStateFlow<Connection?>(fixtureConnection)
            override fun save(connection: Connection) { this.connection.value = connection }
            override fun clear() { connection.value = null }
        }
        val paneSource = testPane("pane-2", "space-a", "tab-a")
        val paneMoved = testPane("pane-new-1", "space-b", "tab-new")
        val fixtureSnapshot = SnapshotResponse("connected", ControlAuthority("lead", "epoch-1"), DeviceAuthorization(false, null, true),
            agents = listOf(paneSource, paneMoved), shellPanes = emptyList(),
            workspaces = listOf(WorkspaceSummary("space-a", 1, "Source", true, "tab-a", 1, 1, host = "host-a"),
                WorkspaceSummary("space-b", 2, "Destination", false, "tab-new", 1, 1, host = "host-a")),
            tabs = listOf(TabSummary("tab-a", "space-a", 1, "Source", true, 1, "host-a"),
                TabSummary("tab-new", "space-b", 1, "Moved", false, 1, "host-a")), ts = 1)
        fun layout(id: String, workspace: String, tab: String): PaneLayoutRead {
            val rect = LayoutRect(0, 0, 80, 24)
            return PaneLayoutRead("layout", LayoutSnapshot(workspace, tab, false, rect, id, listOf(LayoutPane(id, true, rect)), emptyList()))
        }
        var receiptReads = 0
        var writes = 0
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(
                mux = MuxConfigResponse("herdr", mapOf("paneLayout" to true, "paneMove" to true, "tabTransfer" to true)),
                control = ControlCapabilityResponse(mapOf("controlOperations" to true))), 200)
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(fixtureSnapshot, 200)
            override suspend fun paneLayout(connection: Connection, address: PaneAddress) =
                ApiResult.Success(PaneLayoutReadResponse(true, layout("pane-new-1", "space-b", "tab-new")), 200)
            override suspend fun planPaneLayout(connection: Connection, address: PaneAddress, action: kotlinx.serialization.json.JsonObject) =
                ApiResult.Success(PaneLayoutPlanResponse(true, "plan-2", System.currentTimeMillis() + 30_000, "move", buildJsonObject {
                    put("verb", "move")
                    put("sourcePaneId", address.paneId)
                    put("destination", "tab")
                    put("focusChanges", false)
                    put("mayCloseSourceTab", true)
                }, layout(address.paneId, "space-a", "tab-a")), 200)
            override suspend fun controlOperation(connection: Connection, scope: Scope, requestId: String): ApiResult<ControlOperationResponse> {
                receiptReads++
                return ApiResult.Success(ControlOperationResponse(true, ControlOperation(1, requestId, "pending", "paneMove", "a".repeat(64), 1, 1)), 200)
            }
            override suspend fun applyPaneLayout(connection: Connection, address: PaneAddress, requestId: String, planToken: String,
                action: kotlinx.serialization.json.JsonObject): ApiResult<PaneLayoutOperationResponse> {
                writes++
                return ApiResult.Failure(ApiFailure.Timeout)
            }
        }
        val responseFixture = CollieRepository(api, connections, app.container.originValidator)
        val store = app.container.paneLayoutIntentStore
        val fixtureCipher = app.container.startupCipher("com.lateapex.collie.layout-intents.v1")
        legacyActivityFixture.installRepository(responseFixture)
        responseFixture.dispose()
        val activityIntent = TabTransferActivity.intent(app, scope, "tab-a", "space-a")
        legacyActivityFixture.owner.envelope(NavigationTarget(
            NavigationTargetKind.TAB, scope, workspaceId = "space-a", tabId = "tab-a",
        )).putOn(activityIntent)
        val controller = Robolectric.buildActivity(TabTransferActivity::class.java, activityIntent).create()
        try {
            var activity = controller.get()
            val repository = LegacyFixtureDependencies.activityBoundRepository(app.container, legacyActivityFixture.owner, activity)
            val captured: ScopedReadContext = requireNotNull(repository.readContext(scope))
            val activityActor = requireNotNull(TabTransferActivity::class.java.getDeclaredField("actor").run {
                isAccessible = true
                get(activity) as ScopedReadContext?
            })
            assertEquals("The test snapshot and onCreate use the same exact lane/scope actor", captured.key, activityActor.key)
            assertEquals(captured.connectionIncarnation, activityActor.connectionIncarnation)
            assertTrue(repository.isCurrent(activityActor))
            runBlocking { assertTrue(repository.snapshot(scope, captured) is ApiResult.Success) }
            assertTrue("The actual Activity actor stays current after its owner-scoped fixture snapshot",
                repository.isCurrent(activityActor))
            val route = requireNotNull(captured.savedServerCustodyRoute())
            assertEquals(legacyActivityFixture.owner.serverId, route.serverId)
            assertEquals(legacyActivityFixture.owner.credentialIncarnation, route.credentialIncarnation)
            val transferOwner = PaneTransferOwner.from(activityActor, "space-a", "tab-a", route)
            assertEquals(legacyActivityFixture.owner.serverId, transferOwner.savedServerRoute!!.serverId)
            assertEquals(legacyActivityFixture.owner.credentialIncarnation, transferOwner.credentialIncarnation)
            val first = PaneTransferMember("pane-1", "a".repeat(64))
            val second = PaneTransferMember("pane-2", "b".repeat(64))
            val initial = PaneTransferIntent(transferOwner, activityActor.key.connectionGeneration, activityActor.key.leadEpoch, "transfer-1", "new_tab", "space-b", "Moved", null,
                listOf(PaneTransferRecipeStep("right", 0.5)), listOf(first, second), sourceLayout = PaneTransferLayout(0, 0, 80, 24, false, "pane-1",
                    listOf(PaneTransferLayoutCell("pane-1", true, 0, 0, 40, 24), PaneTransferLayoutCell("pane-2", false, 40, 0, 40, 24)), emptyList()))
            val firstChild = PaneLayoutIntent(PaneLayoutIntentOwner.from(activityActor, first.originalPaneId, route), activityActor.key.connectionGeneration,
                activityActor.key.leadEpoch, "child-1", "plan-1", transferChildAction(initial, firstStep = true).toString(), "tab-a", "space-a")
            assertEquals(transferOwner.savedServerRoute, firstChild.owner.savedServerRoute)
            assertEquals(transferOwner.credentialIncarnation, firstChild.owner.credentialIncarnation)

            // Let the real onCreate refresh finish against the empty journal before seeding a
            // recovered child. The supported stop/start refresh then discovers that child.
            controller.start().resume()
            fun awaitNotice(resource: Int) {
                val expected = activity.getString(resource)
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                fun visible() = descendants(activity.window.decorView).filterIsInstance<TextView>().any { it.text == expected }
                while (!visible() && System.nanoTime() < deadline) {
                    shadowOf(activity.mainLooper).idle()
                    Thread.sleep(10)
                }
                shadowOf(activity.mainLooper).idle()
                assertTrue("Actual TabTransferActivity reaches ${activity.getString(resource)}", visible())
            }
            awaitNotice(R.string.tab_transfer_choose_destination)
            if (viaControls) {
                descendants(activity.window.decorView).filterIsInstance<Button>().single {
                    it.text == activity.getString(R.string.tab_transfer_new_tab)
                }.performClick()
                shadowOf(activity.mainLooper).idle()
                val choices = (org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).listView
                assertEquals("Destination", choices.adapter.getItem(0))
                choices.performItemClick(null, 0, 0L)
                awaitNotice(R.string.tab_transfer_layout_unavailable)
                assertEquals(0, writes)
            }
            assertTrue("Recovery remains fenced to the Activity's original owner actor", repository.isCurrent(activityActor))
            assertTrue(store.beginTransfer(initial))
            assertTrue(store.reserveTransferChild(transferOwner, initial.transferId, firstChild))
            assertTrue(store.completeTransferChild(transferOwner, initial.transferId, firstChild.requestId,
                PaneTransferStepResult(true, "pane-new-1", "space-b", "tab-new", first.witness, "tab-new")))
            val progressed = store.transfer(transferOwner)!!
            val secondChild = PaneLayoutIntent(PaneLayoutIntentOwner.from(activityActor, second.originalPaneId, route), activityActor.key.connectionGeneration,
                activityActor.key.leadEpoch, "child-2", "plan-2", transferChildAction(progressed, firstStep = false).toString(), "tab-a", "space-a")
            assertEquals(transferOwner.savedServerRoute, secondChild.owner.savedServerRoute)
            assertEquals(transferOwner.credentialIncarnation, secondChild.owner.credentialIncarnation)
            if (viaControls) {
                controller.pause().stop().start().resume()
                fun moveNext(): androidx.appcompat.app.AlertDialog {
                    shadowOf(activity.mainLooper).idle()
                    val next = descendants(activity.window.decorView).filterIsInstance<Button>().single {
                        it.text == activity.getString(R.string.tab_transfer_move_next)
                    }
                    assertTrue(next.isEnabled)
                    next.performClick()
                    shadowOf(activity.mainLooper).idle()
                    return (org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog)
                        .also { assertTrue(it.isShowing) }
                }
                moveNext().getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
                shadowOf(activity.mainLooper).idle()
                assertEquals(0, writes)
                assertEquals(progressed, store.transfer(transferOwner))
                moveNext().getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
                awaitNotice(R.string.tab_transfer_unknown_notice)
                assertEquals(1, writes)
                assertEquals("unknown", store.transfer(transferOwner)?.activeChild?.state)
            } else {
                assertTrue(store.reserveTransferChild(transferOwner, initial.transferId, secondChild))
            }
            val dispatched = requireNotNull(store.transfer(transferOwner)?.activeChild)
            assertEquals(secondChild.owner, dispatched.owner)
            val expectedWrites = if (viaControls) 1 else 0
            controller.pause().stop().start().resume()
            activity = controller.get()
            awaitNotice(R.string.tab_transfer_unknown_notice)
            val lookup = descendants(activity.window.decorView).filterIsInstance<Button>().firstOrNull { it.text == activity.getString(R.string.tab_transfer_check_outcome) }
            assertNotNull(lookup)
            lookup!!.performClick()
            val receiptDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (receiptReads == 0 && System.nanoTime() < receiptDeadline) {
                shadowOf(activity.mainLooper).idle()
                Thread.sleep(10)
            }
            shadowOf(activity.mainLooper).idle()
            assertEquals(1, receiptReads)
            assertEquals(expectedWrites, writes)
            assertEquals("A pending receipt must leave the local child untouched", dispatched, store.transfer(transferOwner)?.activeChild)

            controller.configurationChange()
            shadowOf(activity.mainLooper).idle()
            activity = controller.get()
            awaitNotice(R.string.tab_transfer_unknown_notice)
            val reopened = PaneLayoutIntentStore(app, fixtureCipher, app.container.json)
            assertEquals(dispatched.requestId, reopened.transfer(transferOwner)?.activeChild?.requestId)
            assertEquals("unknown", reopened.transfer(transferOwner)?.activeChild?.state)
            assertEquals(expectedWrites, writes)
            controller.pause().stop().destroy()
        } finally {
        }
    }

    private fun testPane(id: String, workspaceId: String, tabId: String) = PaneSummary(
        paneId = id, workspaceId = workspaceId, workspaceLabel = workspaceId, workspaceNumber = 1, tabId = tabId,
        agent = "Claude", status = AgentStatus.WORKING, cwd = "/repo", focused = false, kind = "agent", host = "host-a", session = "session-a")

    private fun transferChildAction(parent: PaneTransferIntent, firstStep: Boolean) = buildJsonObject {
        put("kind", JsonPrimitive("move"))
        if (firstStep) put("destination", buildJsonObject {
            put("type", JsonPrimitive("new_tab")); put("workspaceId", JsonPrimitive(parent.destinationWorkspaceId!!)); put("label", JsonPrimitive(parent.destinationLabel!!))
        }) else put("destination", buildJsonObject {
            put("type", JsonPrimitive("tab")); put("tabId", JsonPrimitive("tab-new")); put("split", JsonPrimitive("right"));
            put("targetPaneId", JsonPrimitive("pane-new-1")); put("ratio", JsonPrimitive(0.5))
        })
        put("transfer", buildJsonObject {
            put("schema", JsonPrimitive(1)); put("transferId", JsonPrimitive(parent.transferId));
            put("sourceWorkspaceId", JsonPrimitive(parent.owner.sourceWorkspaceId)); put("sourceTabId", JsonPrimitive(parent.owner.sourceTabId))
            val remaining = parent.sourceMembers.filter { row -> parent.mappings.none { it.originalPaneId == row.originalPaneId } }
            put("remainingSource", buildJsonArray { remaining.forEach { row -> add(buildJsonObject { put("paneId", JsonPrimitive(row.originalPaneId)); put("witness", JsonPrimitive(row.witness)) }) } })
            if (firstStep) put("destination", JsonNull) else put("destination", buildJsonObject {
                val target = parent.mappings.first()
                put("workspaceId", JsonPrimitive(target.workspaceId)); put("tabId", JsonPrimitive(target.tabId))
                put("members", buildJsonArray { parent.mappings.forEach { row -> add(buildJsonObject { put("paneId", JsonPrimitive(row.currentPaneId)); put("witness", JsonPrimitive(row.witness)) }) } })
            })
        })
    }

    private fun descendants(root: android.view.View): List<android.view.View> = buildList {
        add(root)
        if (root is android.view.ViewGroup) repeat(root.childCount) { addAll(descendants(root.getChildAt(it))) }
    }

    private class TestCipher : SecretCipher {
        private val key = javax.crypto.spec.SecretKeySpec(ByteArray(32) { 3 }, "AES")
        override fun encrypt(plaintext: ByteArray): com.lateapex.collie.data.CipherEnvelope {
            val aes = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding"); aes.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
            return com.lateapex.collie.data.CipherEnvelope(aes.iv, aes.doFinal(plaintext))
        }
        override fun decrypt(envelope: com.lateapex.collie.data.CipherEnvelope): ByteArray {
            val aes = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            aes.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, envelope.iv))
            return aes.doFinal(envelope.ciphertext)
        }
    }
}
