package com.lateapex.collie.ui

import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.core.view.descendants
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
class OrganizationControlCoverageTest {
    private val app = ApplicationProvider.getApplicationContext<CollieApplication>()
    private val plans = mutableListOf<OrganizationAction>()
    private val writes = mutableListOf<OrganizationAction>()
    private var reads = 0
    private val api = object : CollieApi by UnavailableFixtureApi {
        override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(
            BridgeConfigResponse(mux = MuxConfigResponse(capabilities = listOf("workspaceRename", "workspaceFocus",
                "workspaceClose", "workspaceMove", "workspaceMoveBlock", "renameTab", "tabFocus", "closeTab",
                "tabMove", "tabTransfer", "paneMove").associateWith { true }), control = ControlCapabilityResponse(mapOf("controlOperations" to true))), 200)
        override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<SnapshotResponse> {
            reads++
            return ApiResult.Success(SnapshotResponse("connected", ControlAuthority("lead", "organization-epoch"),
                DeviceAuthorization(false, null, true), agents = emptyList(),
                shellPanes = listOf(PaneSummary("pane-a", "a", "Alpha", 1, "t1", "shell", AgentStatus.IDLE, "/fixture", true)),
                workspaces = listOf(WorkspaceSummary("a", 1, "Alpha", true, "t1", 2, 1),
                    WorkspaceSummary("b", 2, "Beta", false, "t3", 1, 0)),
                tabs = listOf(TabSummary("t1", "a", 1, "One", true, 1),
                    TabSummary("t2", "a", 2, "Two", false, 0), TabSummary("t3", "b", 1, "Three", false, 0)),
                ts = System.currentTimeMillis()), 200)
        }
        override suspend fun planOrganization(connection: Connection, scope: Scope, action: OrganizationAction): ApiResult<OrganizationPlanResponse> {
            plans += action
            val wireAction = buildJsonObject {
                put("kind", action.kind)
                if (action.path.first() == "tab") put("tabId", action.path[1])
                if (action.path.first() == "workspace") put("workspaceId", action.path[1])
                for ((name, value) in action.payload) put(name, value)
            }
            val affectedPanes = buildJsonArray {
                add(buildJsonObject {
                    put("paneId", "pane-a")
                    put("label", "Project shell")
                    if (action is OrganizationAction.CloseWorkspace) {
                        put("workspaceId", "a")
                        put("tabId", "t1")
                    }
                })
            }
            val effects = buildJsonObject {
                if (action is OrganizationAction.CloseWorkspace) {
                    val members = if (action.closeGroup) listOf("a", "b") else listOf("a")
                    put("kind", "close")
                    put("workspaceIds", JsonArray(members.map(::JsonPrimitive)))
                    put("workspaceLabels", JsonArray(members.map(::JsonPrimitive)))
                    put("groupPreviewIds", JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))))
                    put("panes", affectedPanes)
                    put("groupCloseRequired", true)
                    put("deletesCheckouts", false)
                } else if (action is OrganizationAction.CloseTab) {
                    put("kind", action.kind)
                    put("tabId", action.tabId)
                    put("workspaceId", "a")
                    put("panes", affectedPanes)
                    put("closesProcesses", true)
                }
            }
            return ApiResult.Success(OrganizationPlanResponse(true, "plan-${plans.size}", System.currentTimeMillis() + 30_000,
                wireAction, effects), 200)
        }
        override suspend fun applyOrganization(connection: Connection, scope: Scope, requestId: String, planToken: String,
            action: OrganizationAction): ApiResult<OrganizationOperationResponse> {
            assertEquals("plan-${plans.size}", planToken)
            assertEquals(plans.last(), action)
            writes += action
            val now = System.currentTimeMillis()
            return ApiResult.Success(OrganizationOperationResponse(true, operation = ControlOperation(
                1, requestId, "succeeded", action.capability, "a".repeat(64), now, now)), 200)
        }
    }

    private lateinit var activity: OrganizeSpacesActivity
    private fun idle() = shadowOf(activity.mainLooper).idle()
    private fun click(label: Int, index: Int = 0) {
        val button = activity.findViewById<ViewGroup>(android.R.id.content).descendants.filterIsInstance<Button>()
            .filter { it.text == activity.getString(label) }.elementAt(index)
        assertTrue("Expected enabled ${button.text} #$index", button.isEnabled)
        button.performClick()
        idle()
    }
    private fun dialog() = (ShadowDialog.getLatestDialog() as AlertDialog).also { assertTrue(it.isShowing) }
    private fun reviewMessage() = dialog().findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString()

    private fun confirm() {
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
    }
    private fun rename(index: Int, from: String, to: String) {
        click(R.string.organization_rename, index)
        val edit = dialog().findViewById<ViewGroup>(android.R.id.content)!!.descendants.filterIsInstance<EditText>().single()
        assertEquals(from, edit.text.toString())
        edit.setText(to)
        confirm()
    }

    @Test fun workspaceAndTabControlsTargetOnlyTheChosenRowAndRequireCloseReview() {
        LegacyActivityFixture(app).use {
            val owner = LegacyFixtureDependencies.captureOwner(app.container,
                Connection(CollieOrigin("https://organization-control.fixture/"), "fixture", "fixture-token"), api)
            val intent = owner.envelope(NavigationTarget(NavigationTargetKind.ORGANIZE))
                .putOn(OrganizeSpacesActivity.intent(app, Scope()))
            val controller = Robolectric.buildActivity(OrganizeSpacesActivity::class.java, intent).create().start().resume()
            activity = controller.get()
            try {
                idle()
                val before = reads
                click(R.string.organization_refresh)
                assertTrue(reads > before)
                rename(0, "Alpha", "A new name")
                click(R.string.organization_focus, 1)
                click(R.string.organization_move_up, 1)
                click(R.string.organization_move_down)
                assertEquals(listOf(OrganizationAction.RenameWorkspace("a", "A new name"),
                    OrganizationAction.FocusWorkspace("b"), OrganizationAction.MoveWorkspace("b", 0),
                    OrganizationAction.MoveWorkspace("a", 2)), writes)

                click(R.string.organization_reorder)
                val options = dialog().listView
                options.performItemClick(options.getChildAt(0), 0, options.adapter.getItemId(0))
                confirm()
                val anchors = dialog().listView
                anchors.performItemClick(anchors.getChildAt(1), 1, anchors.adapter.getItemId(1))
                idle()
                assertEquals(OrganizationAction.ReorderWorkspaces(listOf("a"), null), writes.last())

                click(R.string.organization_open_tabs)
                click(R.string.tab_transfer_open)
                val tab = (ServerNavigationEnvelope.fromIntent(shadowOf(activity).nextStartedActivity) as NavigationDecodeResult.Valid).envelope
                assertEquals(owner.serverId, tab.serverId)
                assertEquals("a", tab.target.workspaceId)
                assertEquals("t1", tab.target.tabId)
                click(R.string.organization_move_pane)
                val pane = (ServerNavigationEnvelope.fromIntent(shadowOf(activity).nextStartedActivity) as NavigationDecodeResult.Valid).envelope
                assertEquals(owner.serverId, pane.serverId)
                assertEquals("pane-a", pane.target.subjectId)
                rename(1, "One", "Updated")
                click(R.string.organization_focus, 2)
                click(R.string.organization_move_up, 2)
                click(R.string.organization_move_down, 1)
                assertEquals(listOf(OrganizationAction.RenameTab("t1", "Updated"), OrganizationAction.FocusTab("t2"),
                    OrganizationAction.MoveTab("t2", 0), OrganizationAction.MoveTab("t1", 2)), writes.takeLast(4))

                val beforeClose = writes.size
                click(R.string.organization_close, 1)
                assertTrue(reviewMessage().contains("Project shell"))
                dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
                idle()
                assertEquals(beforeClose, writes.size)
                click(R.string.organization_close, 1)
                confirm()
                assertEquals(OrganizationAction.CloseTab("t1"), writes.last())
                click(R.string.organization_close)
                assertEquals(OrganizationAction.CloseWorkspace("a", false), plans.last())
                assertTrue(reviewMessage().contains("Alpha") && reviewMessage().contains("Beta"))
                assertTrue(reviewMessage().contains("Project shell"))
                confirm()
                assertEquals(OrganizationAction.CloseWorkspace("a", true), plans.last())
                assertEquals(beforeClose + 1, writes.size)
                confirm()
                assertEquals(OrganizationAction.CloseWorkspace("a", true), writes.last())
                assertEquals(beforeClose + 2, writes.size)
            } finally {
                controller.pause().stop().destroy()
                owner.remove()
            }
        }
    }
}
