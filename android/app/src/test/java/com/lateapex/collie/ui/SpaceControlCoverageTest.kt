package com.lateapex.collie.ui

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import androidx.core.view.descendants
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
class SpaceControlCoverageTest {
    @Test fun filesAndWorkspaceMetadataControlsOpenTheirScopedDestinations() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        LegacyActivityFixture(app).use {
            val workspace = WorkspaceSummary("space-a", 1, "Project", true, "tab-a", 1, 1, host = "build-host")
            val controller = Robolectric.buildActivity(SpaceActivity::class.java, SpaceActivity.intent(app, workspace, "review")).create()
            val activity = controller.get()
            try {
                for ((id, type, key) in listOf(
                    Triple(R.id.files_button, FilesActivity::class.java, "files_target_id"),
                    Triple(R.id.metadata_button, AgentMetadataActivity::class.java, "workspace_id"),
                    Triple(R.id.changes_button, ChangesActivity::class.java, "workspace_id"),
                )) {
                    activity.findViewById<View>(id).performClick()
                    val opened = shadowOf(activity).nextStartedActivity
                    assertEquals(type.name, opened.component?.className)
                    assertEquals("space-a", opened.getStringExtra(key))
                    assertEquals("build-host", opened.getStringExtra("host"))
                    assertEquals("review", opened.getStringExtra("session"))
                }
            } finally { controller.destroy() }
        }
    }

    @Test fun unpairedBannerOpensDeviceSettingsAndPairedRefusalIsInformational() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        LegacyActivityFixture(app).use {
            val workspace = WorkspaceSummary("space-a", 1, "Project", true, "tab-a", 1, 1)
            val controller = Robolectric.buildActivity(SpaceActivity::class.java, SpaceActivity.intent(app, workspace, null)).create()
            val activity = controller.get()
            try {
                val banner = activity.findViewById<android.widget.TextView>(R.id.space_read_only_banner)
                val render = SpaceActivity::class.java.getDeclaredMethod("render", SpaceUiState::class.java).apply { isAccessible = true }
                render.invoke(activity, SpaceUiState(loading = false, paired = false))
                assertEquals(activity.getString(R.string.read_only_not_paired), banner.text)
                assertTrue(banner.isClickable)
                banner.performClick()
                val opened = requireNotNull(shadowOf(activity).nextStartedActivity)
                assertEquals(SettingsActivity::class.java.name, opened.component?.className)
                assertTrue(opened.getBooleanExtra(SettingsActivity.EXTRA_FOCUS_DEVICES, false))
                render.invoke(activity, SpaceUiState(loading = false, paired = true))
                assertEquals(activity.getString(R.string.read_only_device_unauthorised), banner.text)
                assertFalse(banner.isClickable)
            } finally { controller.destroy() }
        }
    }

    @Test fun tabActionsRequireARealSelectionAndConfirmBeforeClosing() = withWorkspace {
        val before = snapshots
        val swipe = activity.findViewById<SwipeRefreshLayout>(R.id.swipe_refresh)
        val refresh = SwipeRefreshLayout::class.java.getDeclaredField("mListener").apply { isAccessible = true }
        (refresh.get(swipe) as SwipeRefreshLayout.OnRefreshListener).onRefresh()
        idle()
        assertTrue(snapshots > before)
        chip("Main").performClick()
        assertTrue(chip("Main").isSelected)
        assertTrue(chip("Main").performLongClick())
        action(R.string.tab_action_rename).performClick()
        val edit = sheet().findViewById<ViewGroup>(R.id.collie_sheet_content)!!.descendants.filterIsInstance<EditText>().single()
        assertEquals("Main", edit.text.toString())
        edit.setText("  ")
        action(R.string.tab_action_rename).performClick()
        assertTrue(sheet().isShowing && writes.isEmpty())
        edit.setText(" Renamed ")
        action(R.string.tab_action_rename).performClick()
        idle()
        assertEquals(listOf("rename:tab-a:Renamed"), writes)
        assertTrue(chip("Main").performLongClick())
        val close = action(R.string.tab_action_close)
        close.performClick()
        assertEquals(1, writes.size)
        assertTrue(sheet().isShowing)
        close.performClick()
        idle()
        assertEquals(listOf("rename:tab-a:Renamed", "close:tab-a"), writes)
        chip(activity.getString(R.string.new_space)).performClick()
        assertTrue(sheet().isShowing)
        sheet().dismiss()
        idle()
    }

    @Test fun addingATabAndWorkspaceUsesTheSelectedFolderAndOpensEachCreatedShell() = withWorkspace {
        chip(activity.getString(R.string.new_tab)).performClick()
        idle()
        assertEquals(listOf("createTab:space-a"), writes)
        val newTab = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals("shell-tab", newTab.getStringExtra(PaneActivity.EXTRA_PANE_ID))
        assertTrue(newTab.getBooleanExtra(PaneActivity.EXTRA_FRESH_PANE, false))
        chip(activity.getString(R.string.new_space)).performClick()
        val form = sheet()
        fun views() = form.findViewById<ViewGroup>(R.id.collie_sheet_content)!!.descendants
        fun field(hint: Int) = views().filterIsInstance<EditText>().single { it.hint == activity.getString(hint) }
        fun choose(path: String) = views().filterIsInstance<Button>().single { it.text == path }.performClick()
        field(R.string.space_label_optional).setText("  Review  ")
        val directory = field(R.string.space_directory_optional)
        directory.setText("/manual")
        choose("/fixture")
        assertEquals("", directory.text.toString())
        choose("/fixture/project")
        assertEquals("/fixture/project", directory.text.toString())
        action(R.string.folder_star).performClick()
        action(R.string.folder_unstar).performClick()
        val create = action(R.string.action_create)
        create.performClick()
        idle()
        assertFalse(form.isShowing)
        create.performClick()
        idle()
        assertEquals(listOf("createTab:space-a", "star:/fixture/project:true", "star:/fixture/project:false",
            "createWorkspace:Review:/fixture/project"), writes)
        val workspace = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals("shell-space", workspace.getStringExtra(PaneActivity.EXTRA_PANE_ID))
        assertEquals("/fixture/project", workspace.getStringExtra(PaneActivity.EXTRA_CWD))
        assertEquals("Review", workspace.getStringExtra(PaneActivity.EXTRA_TITLE))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private class Workspace(val activity: SpaceActivity, val writes: List<String>, val snapshotCount: () -> Int) {
        val snapshots get() = snapshotCount()
        fun idle() = shadowOf(activity.mainLooper).idle()
        fun chip(name: String) = activity.findViewById<ViewGroup>(R.id.tab_chips).descendants.first { it.contentDescription == name }
        fun sheet() = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
        fun action(label: Int) = sheet().findViewById<ViewGroup>(R.id.collie_sheet_content)!!.descendants
            .filterIsInstance<Button>().single { it.text == activity.getString(label) }
    }

    private fun withWorkspace(test: Workspace.() -> Unit) {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        LegacyActivityFixture(app).use {
            val workspace = WorkspaceSummary("space-a", 1, "Project", true, "tab-a", 1, 1)
            var snapshots = 0
            val writes = mutableListOf<String>()
            val api = object : CollieApi by UnavailableFixtureApi {
                override suspend fun folders(connection: Connection, scope: Scope) =
                    ApiResult.Success(FoldersResponse(listOf("/fixture/project"), emptyList(), "/fixture"), 200)
                override suspend fun starFolder(connection: Connection, scope: Scope, folder: String, starred: Boolean): ApiResult<FoldersResponse> {
                    writes += "star:$folder:$starred"
                    return ApiResult.Success(FoldersResponse(
                        recent = if (starred) emptyList() else listOf(folder),
                        favourites = if (starred) listOf(folder) else emptyList(),
                        home = "/fixture",
                    ), 200)
                }
                override suspend fun createTab(connection: Connection, scope: Scope, workspaceId: String, label: String?, cwd: String?): ApiResult<CreateResponse> {
                    writes += "createTab:$workspaceId"
                    return ApiResult.Success(CreateResponse(true, CreatedPane("shell-tab", workspaceId, "Project", "tab-b", "/fixture")), 200)
                }
                override suspend fun createWorkspace(connection: Connection, scope: Scope, label: String?, cwd: String?): ApiResult<CreateResponse> {
                    writes += "createWorkspace:$label:$cwd"
                    return ApiResult.Success(CreateResponse(true, CreatedPane("shell-space", "space-b", label.orEmpty(), "tab-c", cwd.orEmpty())), 200)
                }
                override suspend fun refresh(connection: Connection, scope: Scope) = ApiResult.Success(ActionResponse(true), 200)
                override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(
                    mux = MuxConfigResponse(capabilities = listOf("renameTab", "closeTab", "createTab", "createSpace").associateWith { true }),
                ), 200)
                override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<SnapshotResponse> {
                    snapshots++
                    return ApiResult.Success(SnapshotResponse("connected", ControlAuthority("lead", "epoch-space"),
                        DeviceAuthorization(false, null, true), agents = emptyList(), shellPanes = emptyList(),
                        workspaces = listOf(workspace), tabs = listOf(TabSummary("tab-a", "space-a", 1, "Main", true, 1)),
                        ts = System.currentTimeMillis()), 200)
                }
                override suspend fun renameTab(connection: Connection, scope: Scope, tabId: String, label: String): ApiResult<ActionResponse> {
                    writes += "rename:$tabId:$label"
                    return ApiResult.Success(ActionResponse(true), 200)
                }
                override suspend fun closeTab(connection: Connection, scope: Scope, tabId: String): ApiResult<ActionResponse> {
                    writes += "close:$tabId"
                    return ApiResult.Success(ActionResponse(true), 200)
                }
            }
            val owner = LegacyFixtureDependencies.captureOwner(app.container,
                Connection(CollieOrigin("https://space-control.fixture/"), "fixture", "fixture-token"), api)
            val intent = owner.envelope(NavigationTarget(NavigationTargetKind.WORKSPACE, workspaceId = "space-a"))
                .putOn(SpaceActivity.intent(app, workspace, null))
            val controller = Robolectric.buildActivity(SpaceActivity::class.java, intent).create().start().resume()
            val activity = controller.get()
            try {
                Workspace(activity, writes) { snapshots }.apply {
                    idle()
                    test()
                }
            } finally {
                controller.pause().stop().destroy()
                owner.remove()
            }
        }
    }
}
