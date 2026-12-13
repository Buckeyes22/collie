package com.lateapex.collie.ui

import android.app.Activity
import android.content.Intent
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Button
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.BridgeConfigResponse
import com.lateapex.collie.network.CollieApi
import com.lateapex.collie.network.ControlCapabilityResponse
import com.lateapex.collie.network.ControlOperation
import com.lateapex.collie.network.ControlOperationResponse
import com.lateapex.collie.network.MuxConfigResponse
import com.lateapex.collie.network.AgentStatus
import com.lateapex.collie.network.PaneSummary
import com.lateapex.collie.network.SnapshotResponse
import com.lateapex.collie.network.TabSummary
import com.lateapex.collie.network.WorkspaceSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class OrganizeSpacesActivityTest {
    private lateinit var legacyActivityFixture: LegacyActivityFixture

    @Before fun setUpActivityRouting() {
        legacyActivityFixture = LegacyActivityFixture(ApplicationProvider.getApplicationContext())
    }

    @After fun tearDownActivityRouting() {
        legacyActivityFixture.close()
    }

    @Test
    fun organizerIsReachableAsAnInertScopedScreenWithoutConnectionAuthority() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val activity = Robolectric.buildActivity(
            OrganizeSpacesActivity::class.java,
            OrganizeSpacesActivity.intent(context, Scope()),
        ).create().get()

        val content = activity.findViewById<FrameLayout>(android.R.id.content)
        val scroll = content.getChildAt(0) as ScrollView
        val root = scroll.getChildAt(0) as LinearLayout
        val title = root.getChildAt(0) as TextView
        val exactOwner = ActivityServerDestination.retain(activity, (activity.application as CollieApplication).container).ownerDisplayName
        val exactTitle = "${activity.getString(R.string.organization_title)} · $exactOwner"
        assertEquals(exactTitle, title.text)
        assertEquals(exactTitle, title.contentDescription)
        val controls = root.getChildAt(2) as LinearLayout
        val floor = activity.resources.getDimensionPixelSize(R.dimen.collie_touch_target)
        listOf(R.string.organization_refresh, R.string.organization_reorder).forEach { label ->
            val button = findButton(controls, activity.getString(label))
            assertTrue(button.minimumHeight >= floor)
            assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, button.layoutParams.height)
        }
    }

    @Test
    fun viewAllScopeRequiresExplicitSessionSelectionAndDoesNotLoadDefaultWorkspace() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val app = context.applicationContext as CollieApplication
        val connection = Connection(CollieOrigin("https://organization-view-all.fixture/"), "fixture", "paired-view-all-fixture-token")
        val requestedScopes = mutableListOf<Scope>()
        var writes = 0
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<SnapshotResponse> {
                requestedScopes += scope
                return ApiResult.Success(SnapshotResponse(bridge = "connected", agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = System.currentTimeMillis()), 200)
            }
            override suspend fun config(connection: Connection, scope: Scope): ApiResult<BridgeConfigResponse> {
                requestedScopes += scope
                return ApiResult.Success(BridgeConfigResponse(), 200)
            }
            override suspend fun applyOrganization(
                connection: Connection,
                scope: Scope,
                requestId: String,
                planToken: String,
                action: com.lateapex.collie.network.OrganizationAction,
            ): ApiResult<com.lateapex.collie.network.OrganizationOperationResponse> {
                writes++
                return ApiResult.Failure(com.lateapex.collie.network.ApiFailure.Network("Unexpected fixture mutation"))
            }
        }
        val owner = LegacyFixtureDependencies.captureOwner(app.container, connection, api)
        val intent = OrganizeSpacesActivity.intent(context, Scope(viewAll = true))
        owner.envelope(NavigationTarget(NavigationTargetKind.ORGANIZE, Scope(viewAll = true))).putOn(intent)
        val activity = Robolectric.buildActivity(OrganizeSpacesActivity::class.java, intent).create().start().resume().get()
        try {
            val destination = ActivityServerDestination.retain(activity, app.container)
            assertEquals(owner.serverId, destination.serverId)
            assertEquals(owner.credentialIncarnation, destination.credentialIncarnation)
            assertEquals(Scope(viewAll = true), destination.target?.scope)
            assertTrue(destination.hasLane)
            assertTrue(destination.available)
            val content = activity.findViewById<FrameLayout>(android.R.id.content)
            val unavailable = content.getChildAt(0) as TextView
            assertEquals(activity.getString(R.string.server_destination_unavailable), unavailable.text)
            assertTrue("view-all must not issue a default-scope workspace read", requestedScopes.isEmpty())
            assertEquals(0, writes)

            val selectedScope = Scope(host = "host-a", session = "session-a")
            val selectedIntent = OrganizeSpacesActivity.intent(context, selectedScope)
            owner.envelope(NavigationTarget(NavigationTargetKind.ORGANIZE, selectedScope)).putOn(selectedIntent)
            val selected = Robolectric.buildActivity(OrganizeSpacesActivity::class.java, selectedIntent).create().start().resume().get()
            try {
                shadowOf(selected.mainLooper).idle()
                val selectedDestination = ActivityServerDestination.retain(selected, app.container)
                assertEquals(owner.serverId, selectedDestination.serverId)
                assertEquals(owner.credentialIncarnation, selectedDestination.credentialIncarnation)
                assertEquals(selectedScope, selectedDestination.target?.scope)
                assertEquals(listOf(selectedScope, selectedScope), requestedScopes)
                assertTrue(collectText(selected.findViewById(android.R.id.content)).contains(selected.getString(R.string.organization_ready)))
                assertEquals(0, writes)
            } finally {
                selected.finish()
                shadowOf(selected.mainLooper).idle()
            }
        } finally {
            activity.finish()
            owner.remove()
        }
    }

    @Test
    fun recreatedUnknownActionAllowsOnlyReadOnlyOutcomeChecksAndRetainsUnknown() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val app = context.applicationContext as CollieApplication
        val checkScope = Scope()
        var receiptState = "unknown"
        var reads = 0
        var writes = 0
        val initialConnection = Connection(CollieOrigin("https://organization.fixture/"), "fixture", "token")
        val action = com.lateapex.collie.network.OrganizationAction.FocusWorkspace("space-a")
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(
                BridgeConfigResponse(
                    mux = MuxConfigResponse(capabilities = mapOf("workspaceFocus" to true)),
                    control = ControlCapabilityResponse(mapOf("controlOperations" to true)),
                ), 200,
            )
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(
                SnapshotResponse("connected", agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = System.currentTimeMillis()), 200,
            )
            override suspend fun planOrganization(connection: Connection, scope: Scope, requested: com.lateapex.collie.network.OrganizationAction): ApiResult<com.lateapex.collie.network.OrganizationPlanResponse> {
                assertEquals(checkScope, scope)
                assertEquals(action, requested)
                val expected = kotlinx.serialization.json.buildJsonObject {
                    put("kind", kotlinx.serialization.json.JsonPrimitive(action.kind))
                    put("workspaceId", kotlinx.serialization.json.JsonPrimitive("space-a"))
                }
                return ApiResult.Success(com.lateapex.collie.network.OrganizationPlanResponse(
                    true, "fixture-plan", System.currentTimeMillis() + 30_000, expected,
                    kotlinx.serialization.json.JsonObject(emptyMap()),
                ), 200)
            }
            override suspend fun applyOrganization(
                connection: Connection,
                scope: Scope,
                requestId: String,
                planToken: String,
                requested: com.lateapex.collie.network.OrganizationAction,
            ): ApiResult<com.lateapex.collie.network.OrganizationOperationResponse> {
                assertEquals(checkScope, scope)
                assertEquals(action, requested)
                writes++
                return ApiResult.NotModified(null)
            }
            override suspend fun controlOperation(connection: Connection, scope: Scope, requestId: String): ApiResult<ControlOperationResponse> {
                assertEquals(checkScope, scope)
                reads++
                if (receiptState == "offline") return ApiResult.Failure(com.lateapex.collie.network.ApiFailure.Timeout)
                val now = System.currentTimeMillis()
                return ApiResult.Success(ControlOperationResponse(true, ControlOperation(1, requestId, receiptState, "workspaceFocus", "a".repeat(64), now, now)), 200)
            }
        }
        val owner = LegacyFixtureDependencies.captureOwner(app.container, initialConnection, api)
        val intent = OrganizeSpacesActivity.intent(context, checkScope)
        owner.envelope(NavigationTarget(NavigationTargetKind.ORGANIZE, checkScope)).putOn(intent)
        for (state in listOf("succeeded", "refused", "unknown", "offline")) {
            receiptState = state
            val originalController = Robolectric.buildActivity(OrganizeSpacesActivity::class.java, intent).create().start().resume()
            val original = originalController.get()
            shadowOf(original.mainLooper).idle()
            val originalDestination = ActivityServerDestination.retain(original, app.container)
            assertEquals(owner.serverId, originalDestination.serverId)
            assertEquals(owner.credentialIncarnation, originalDestination.credentialIncarnation)
            assertEquals(checkScope, originalDestination.target?.scope)
            assertTrue(collectText(original.findViewById(android.R.id.content)).contains(original.getString(R.string.organization_ready)))

            val beforeMutation = writes
            OrganizeSpacesActivity::class.java.getDeclaredMethod("runAction", com.lateapex.collie.network.OrganizationAction::class.java)
                .apply { isAccessible = true }.invoke(original, action)
            shadowOf(original.mainLooper).idle()
            assertEquals(beforeMutation + 1, writes)
            assertTrue(collectText(original.findViewById(android.R.id.content)).contains(original.getString(R.string.organization_unknown_notice)))
            val saved = Bundle()
            originalController.saveInstanceState(saved)
            val requestId = requireNotNull(saved.getString("organization_uncertain_request"))
            assertTrue("request identity must come from the actual dispatched mutation", requestId.matches(Regex("[A-Za-z0-9_-]{1,128}")))
            originalController.pause().stop().destroy()

            val restoredController = Robolectric.buildActivity(OrganizeSpacesActivity::class.java, intent).create(saved).start().resume()
            val activity = restoredController.get()
            try {
                shadowOf(activity.mainLooper).idle()
                val destination = ActivityServerDestination.retain(activity, app.container)
                assertEquals(owner.serverId, destination.serverId)
                assertEquals(owner.credentialIncarnation, destination.credentialIncarnation)
                assertEquals(checkScope, destination.target?.scope)
                val check = findButton(activity.findViewById(android.R.id.content), activity.getString(R.string.organization_check_outcome))
                assertTrue("read-only outcome control should be restored from the saved owner stamp", check.isEnabled)
                val readsBeforeCheck = reads
                check.performClick()
                shadowOf(activity.mainLooper).idle()
                assertEquals(readsBeforeCheck + 1, reads)
                assertEquals("outcome review must not replay the original mutation", beforeMutation + 1, writes)
                val text = collectText(activity.findViewById(android.R.id.content))
                when (state) {
                    "succeeded" -> assertTrue(text.contains(activity.getString(R.string.organization_succeeded)))
                    "refused" -> assertTrue(text.contains(activity.getString(R.string.organization_refused)))
                    "offline" -> {
                        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
                        shadowOf(activity.mainLooper).idle()
                        assertTrue(collectText(activity.findViewById(android.R.id.content)).contains(activity.getString(R.string.organization_ready)))
                        assertEquals(beforeMutation + 1, writes)
                    }
                    else -> {
                        assertTrue(text.contains(activity.getString(R.string.organization_unknown_notice)))
                        assertTrue(findButton(activity.findViewById(android.R.id.content), activity.getString(R.string.organization_check_outcome)).isEnabled)
                    }
                }
            } finally {
                restoredController.pause().stop().destroy()
                shadowOf(activity.mainLooper).idle()
            }
        }
        owner.remove()
    }

    @Test
    fun transferEntryOpensWholeTabProgressForExactVisibleTabAndOwner() =
        checkChildResult(R.string.tab_transfer_open, Activity.RESULT_OK, refresh = true)

    @Test
    fun cancelledTransferStillRefreshesTheVisibleWorkspace() =
        checkChildResult(R.string.tab_transfer_open, Activity.RESULT_CANCELED, refresh = true)

    @Test
    fun completedPaneLayoutRefreshesTheVisibleWorkspace() =
        checkChildResult(R.string.organization_move_pane, Activity.RESULT_OK, refresh = true)

    @Test
    fun cancelledPaneLayoutKeepsTheCurrentWorkspaceWithoutRefreshing() =
        checkChildResult(R.string.organization_move_pane, Activity.RESULT_CANCELED, refresh = false)

    private fun checkChildResult(control: Int, result: Int, refresh: Boolean) {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val app = context.applicationContext as CollieApplication
        val scope = Scope(host = "host-a", session = "session-a")
        val pane = PaneSummary("pane-a", "space-a", "Space A", 1, "tab-a", "shell", AgentStatus.UNKNOWN, "/tmp", false, host = "host-a", session = "session-a", paneLabel = "Terminal A")
        val state = SnapshotResponse(
            "connected", agents = emptyList(), shellPanes = listOf(pane),
            workspaces = listOf(WorkspaceSummary("space-a", 1, "Space A", true, "tab-a", 1, 1, host = "host-a")),
            tabs = listOf(TabSummary("tab-a", "space-a", 1, "Tab A", true, 1, host = "host-a")),
            ts = System.currentTimeMillis(),
        )
        val snapshots = mutableListOf<Scope>()
        var revision = "Original workspace"
        run {
            val initialConnection = Connection(CollieOrigin("https://organization.fixture/"), "fixture", "token")
            val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
                override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(
                    BridgeConfigResponse(mux = MuxConfigResponse(capabilities = mapOf("paneMove" to true, "paneLayout" to true, "tabTransfer" to true)), control = ControlCapabilityResponse(mapOf("controlOperations" to true))), 200,
                )
                override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<SnapshotResponse> {
                    snapshots += scope
                    return ApiResult.Success(state.copy(
                        workspaces = listOf(state.workspaces.single().copy(label = revision)),
                    ), 200)
                }
            }
            val owner = LegacyFixtureDependencies.captureOwner(app.container, initialConnection, api)
            val intent = OrganizeSpacesActivity.intent(context, scope)
            owner.envelope(NavigationTarget(NavigationTargetKind.ORGANIZE, scope)).putOn(intent)
            val controller = Robolectric.buildActivity(OrganizeSpacesActivity::class.java, intent).create()
            val activity = controller.get()
            val destination = ActivityServerDestination.retain(activity, app.container)
            assertEquals(owner.serverId, destination.serverId)
            assertEquals(owner.credentialIncarnation, destination.credentialIncarnation)
            val repository = destination.repository
            val exactActivityActor = requireNotNull(repository.readContext(scope, null))
            kotlinx.coroutines.runBlocking { assertTrue(repository.snapshot(expectedContext = exactActivityActor) is ApiResult.Success) }
            controller.start().resume()
            shadowOf(activity.mainLooper).idle()
            findButton(activity.findViewById(android.R.id.content), activity.getString(R.string.organization_open_tabs)).performClick()
            shadowOf(activity.mainLooper).idle()
            try {
                val root = activity.findViewById<android.view.View>(android.R.id.content)
                val before = snapshots.size
                assertTrue(collectText(root).contains("Original workspace"))
                assertTrue(findButton(root, activity.getString(control)).performClick())
                shadowOf(activity.mainLooper).idle()
                val started = requireNotNull(shadowOf(activity).nextStartedActivityForResult).intent
                if (control == R.string.tab_transfer_open) {
                    assertEquals(TabTransferActivity::class.java.name, started.component?.className)
                    assertEquals("tab-a", started.getStringExtra("tab-transfer-tab"))
                    assertEquals("space-a", started.getStringExtra("tab-transfer-workspace"))
                    assertEquals("host-a", started.getStringExtra("tab-transfer-host"))
                    assertEquals("session-a", started.getStringExtra("tab-transfer-session"))
                } else {
                    assertEquals(LayoutActivity::class.java.name, started.component?.className)
                    assertEquals("pane-a", started.getStringExtra(LayoutActivity.EXTRA_PANE_ID))
                    assertEquals("host-a", started.getStringExtra(LayoutActivity.EXTRA_HOST))
                    assertEquals("session-a", started.getStringExtra(LayoutActivity.EXTRA_SESSION))
                }
                assertEquals(before, snapshots.size)
                revision = "Updated workspace"
                shadowOf(activity).receiveResult(started, result, Intent())
                shadowOf(activity.mainLooper).idle()
                assertEquals(if (refresh) listOf(scope) else emptyList(), snapshots.drop(before))
                assertTrue(collectText(root).contains(if (refresh) "Updated workspace" else "Original workspace"))
            } finally {
                controller.pause().stop().destroy()
                owner.remove()
            }
        }
    }

    private fun findButton(view: android.view.View, label: String): Button {
        if (view is Button && view.text.toString() == label) return view
        if (view is android.view.ViewGroup) for (index in 0 until view.childCount) {
            runCatching { findButton(view.getChildAt(index), label) }.getOrNull()?.let { return it }
        }
        error("Button not found: $label")
    }

    private fun collectText(view: android.view.View): String = when (view) {
        is TextView -> view.text.toString()
        is android.view.ViewGroup -> (0 until view.childCount).joinToString(" ") { collectText(view.getChildAt(it)) }
        else -> ""
    }
}
