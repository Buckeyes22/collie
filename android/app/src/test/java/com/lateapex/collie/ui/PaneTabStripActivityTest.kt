package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.R
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.*
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows.shadowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
class PaneTabStripActivityTest {
    private lateinit var destinations: LegacyActivityFixture
    @Before fun installDestinations() {
        destinations = LegacyActivityFixture(ApplicationProvider.getApplicationContext())
    }
    @org.junit.After fun closeDestinations() { destinations.close() }
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun resetPreferences() {
        context.getSharedPreferences(NativePreferences.PREFERENCES, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun paneChromeEnumeratesTabsAndPanesMarksCurrentAndPersistsTheFold() {
        val activity = Robolectric.buildActivity(PaneActivity::class.java, paneIntent()).create().get()
        val state = PaneUiState(
            loading = false,
            canWrite = true,
            panes = listOf(
                pane("p1", "t1"),
                pane("p2", "t2"),
                pane("p3", "t2"),
            ),
            tabs = listOf(tab("t2", 2), tab("t1", 1)),
            mux = MuxConfigResponse(capabilities = mapOf("createTab" to true)),
        )
        PaneActivity::class.java.getDeclaredMethod("render", PaneUiState::class.java).apply {
            isAccessible = true
            invoke(activity, state)
        }

        val tabs = activity.findViewById<LinearLayout>(R.id.tab_items)
        val panes = activity.findViewById<LinearLayout>(R.id.pane_items)
        assertEquals(2, tabs.childCount)
        assertEquals(2, panes.childCount)
        assertFalse(tabs.getChildAt(0).isSelected)
        assertTrue(tabs.getChildAt(1).isSelected)
        assertTrue(panes.getChildAt(0).isSelected)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.new_tab_button).visibility)

        activity.findViewById<View>(R.id.hide_tabs_button).performClick()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.tab_strip).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.show_tabs_button).visibility)
        assertFalse(NativePreferences(context).paneStripsVisible)

        activity.findViewById<View>(R.id.show_tabs_button).performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.tab_strip).visibility)
        assertTrue(NativePreferences(context).paneStripsVisible)
    }

    @Test
    fun longPressAndActiveRetapOpenActionsWithoutBreakingInactiveNavigation() {
        val activity = Robolectric.buildActivity(PaneActivity::class.java, paneIntent()).create().get()
        val state = PaneUiState(
            loading = false,
            canWrite = true,
            panes = listOf(pane("p1", "t1"), pane("p2", "t2"), pane("p3", "t2")),
            tabs = listOf(tab("t1", 1), tab("t2", 2)),
            mux = MuxConfigResponse(
                capabilities = mapOf(
                    "renameTab" to true,
                    "closeTab" to true,
                    "renamePane" to true,
                    "closePane" to true,
                ),
            ),
        )
        PaneActivity::class.java.getDeclaredMethod("render", PaneUiState::class.java).apply {
            isAccessible = true
            invoke(activity, state)
        }
        val tabs = activity.findViewById<LinearLayout>(R.id.tab_items)
        val panes = activity.findViewById<LinearLayout>(R.id.pane_items)

        tabs.getChildAt(1).performClick()
        assertTrue(ShadowDialog.getLatestDialog() is BottomSheetDialog)
        ShadowDialog.getLatestDialog().dismiss()

        assertTrue(tabs.getChildAt(0).performLongClick())
        assertTrue(ShadowDialog.getLatestDialog() is BottomSheetDialog)
        ShadowDialog.getLatestDialog().dismiss()

        panes.getChildAt(0).performClick()
        assertTrue(ShadowDialog.getLatestDialog() is BottomSheetDialog)
        ShadowDialog.getLatestDialog().dismiss()

        assertTrue(panes.getChildAt(1).performLongClick())
        assertTrue(ShadowDialog.getLatestDialog() is BottomSheetDialog)
    }

    @Test
    fun tabStripRenameAndCloseStayInOneSheetWithBlastRadiusConfirmation() {
        val activity = Robolectric.buildActivity(PaneActivity::class.java, paneIntent()).create().get()
        renderActionsState(activity)
        val tabs = activity.findViewById<LinearLayout>(R.id.tab_items)

        tabs.getChildAt(1).performClick()
        val dialog = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
        button(dialog, activity.getString(R.string.tab_action_rename)).performClick()

        assertSame(dialog, ShadowDialog.getLatestDialog())
        assertTrue(dialog.isShowing)
        assertEquals("t2", descendants(requireNotNull(dialog.findViewById<View>(R.id.collie_sheet_content)))
            .filterIsInstance<EditText>().single().text.toString())

        button(dialog, activity.getString(R.string.pane_action_cancel)).performClick()
        val close = button(dialog, activity.getString(R.string.tab_action_close))
        close.performClick()

        assertTrue(dialog.isShowing)
        assertEquals("Tap again to close 2 panes", close.text.toString())
        assertFalse(activity.isFinishing)
    }

    @Test
    fun paneStripRenameAndCloseStayInOneSheetWithPaneConfirmation() {
        val activity = Robolectric.buildActivity(PaneActivity::class.java, paneIntent()).create().get()
        renderActionsState(activity)
        val panes = activity.findViewById<LinearLayout>(R.id.pane_items)

        panes.getChildAt(0).performClick()
        val dialog = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
        button(dialog, activity.getString(R.string.pane_action_rename)).performClick()

        assertSame(dialog, ShadowDialog.getLatestDialog())
        assertTrue(descendants(requireNotNull(dialog.findViewById<View>(R.id.collie_sheet_content)))
            .filterIsInstance<EditText>().any())

        button(dialog, activity.getString(R.string.pane_action_cancel)).performClick()
        val close = button(dialog, activity.getString(R.string.pane_action_close))
        close.performClick()

        assertTrue(dialog.isShowing)
        assertEquals(activity.getString(R.string.pane_close_again), close.text.toString())
        assertFalse(activity.isFinishing)
    }

    @Test fun stripAndReadOnlyMenusDismissWithoutChangingTheSelection() {
        val controller = Robolectric.buildActivity(PaneActivity::class.java, paneIntent()).create()
        val activity = controller.get()
        try {
            for (writable in listOf(true, false)) {
                renderActionsState(activity, writable)
                for ((id, index) in listOf(R.id.tab_items to 1, R.id.pane_items to 0)) {
                    val selected = activity.findViewById<LinearLayout>(id).getChildAt(index)
                    selected.performClick()
                    val sheet = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
                    assertTrue(sheet.isShowing)
                    if (!writable) {
                        val controls = descendants(sheet.findViewById<View>(R.id.collie_sheet_content)!!)
                        assertEquals(1, controls.filterIsInstance<MaterialButton>().count())
                    }
                    button(sheet, activity.getString(R.string.pane_action_cancel)).performClick()
                    assertFalse(sheet.isShowing)
                    assertTrue(selected.isSelected)
                    assertFalse(activity.isFinishing)
                }
            }
        } finally { controller.destroy() }
    }

    @Test fun stripTabRenameNeedsNonblankLabelAndSendsOnlyTheTrimmedValue() = verifyStripWrite(false, false)
    @Test fun stripPaneRenameSendsOnlyTheTrimmedValue() = verifyStripWrite(true, false)
    @Test fun stripTabCloseRequiresSecondTapAndNavigatesToRemainingPane() = verifyStripWrite(false, true)
    @Test fun stripPaneCloseRequiresSecondTapAndFinishesCurrentPane() = verifyStripWrite(true, true)

    private fun verifyStripWrite(pane: Boolean, closing: Boolean) = withWritableStrip { activity, writes ->
        val id = if (pane) R.id.pane_items else R.id.tab_items
        activity.findViewById<LinearLayout>(id).getChildAt(if (pane) 0 else 1).performClick()
        val sheet = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
        if (closing) {
            val close = button(sheet, activity.getString(if (pane) R.string.pane_action_close else R.string.tab_action_close))
            close.performClick()
            assertTrue(sheet.isShowing && writes.isEmpty())
            close.performClick()
            assertEquals(listOf(if (pane) "close:p2" else "close:t2"), writes)
            if (!pane) assertEquals("p1", shadowOf(activity).nextStartedActivity.getStringExtra(PaneActivity.EXTRA_PANE_ID))
            assertTrue(activity.isFinishing)
        } else {
            button(sheet, activity.getString(if (pane) R.string.pane_action_rename else R.string.tab_action_rename)).performClick()
            val field = descendants(sheet.findViewById<View>(R.id.collie_sheet_content)!!).filterIsInstance<EditText>().single()
            val save = button(sheet, activity.getString(if (pane) R.string.pane_rename_save else R.string.tab_action_rename))
            if (!pane) {
                field.setText("   ")
                save.performClick()
                assertTrue(sheet.isShowing && writes.isEmpty())
            }
            field.setText("  Project review  ")
            save.performClick()
            assertEquals(listOf(if (pane) "rename:p2:Project review" else "rename:t2:Project review"), writes)
        }
        assertFalse(sheet.isShowing)
    }

    @Test fun newTabUsesTheCurrentWorkspaceAndOpensTheReturnedShell() = withWritableStrip { activity, writes ->
        val create = activity.findViewById<View>(R.id.new_tab_button)
        assertTrue(create.visibility == View.VISIBLE && create.isEnabled)
        create.performClick()
        assertEquals(listOf("create:desk:work:w1"), writes)
        val child = shadowOf(activity).nextStartedActivity
        assertEquals("p4", child.getStringExtra(PaneActivity.EXTRA_PANE_ID))
        assertEquals("t3", child.getStringExtra(PaneActivity.EXTRA_TAB_LABEL))
        assertEquals("desk", child.getStringExtra(PaneActivity.EXTRA_HOST))
        assertEquals("work", child.getStringExtra(PaneActivity.EXTRA_SESSION))
        assertEquals("shell", child.getStringExtra(PaneActivity.EXTRA_AGENT))
        assertTrue(child.getBooleanExtra(PaneActivity.EXTRA_FRESH_PANE, false))
        assertTrue(activity.isFinishing)
    }

    @Test fun paneActionsCloseOnlyAfterTheSeparateConfirmation() = withWritableStrip { activity, writes ->
        activity.findViewById<View>(R.id.refresh_button).performClick()
        val sheet = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
        sheet.findViewById<View>(R.id.pane_action_close_button)!!.performClick()
        val confirm = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
        assertTrue(confirm !== sheet && confirm.isShowing)
        assertTrue(writes.isEmpty())
        assertFalse(activity.isFinishing)
        confirm.findViewById<View>(R.id.pane_close_again)!!.performClick()
        assertFalse(confirm.isShowing)
        assertEquals(listOf("close:p2"), writes)
        assertTrue(activity.isFinishing)
    }

    @Test fun switcherFoldsShellAndLauncherSectionsAndUsesTheSelectedCommand() = withWritableStrip { activity, writes ->
        activity.findViewById<View>(R.id.switcher_handle).performClick()
        val sheet = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
        fun buttons() = descendants(sheet.findViewById<View>(R.id.collie_sheet_content)!!).filterIsInstance<MaterialButton>()
        for ((header, label) in listOf(R.string.pane_switcher_shells to "Auxiliary", R.string.pane_switcher_launch to "Fixture command")) {
            fun fold() = buttons().single { it.text.contains(activity.getString(header)) }.performClick()
            assertTrue(buttons().any { it.text.contains(label) })
            fold()
            assertFalse(buttons().any { it.text.contains(label) })
            fold()
            assertTrue(buttons().any { it.text.contains(label) })
        }
        buttons().single { it.text.contains("Fixture command") }.performClick()
        assertEquals(listOf("launch:p2:fixture --review"), writes)
        assertTrue(sheet.isShowing)
        buttons().single { it.text.contains("Auxiliary") }.performClick()
        assertFalse(sheet.isShowing)
        val child = shadowOf(activity).nextStartedActivity
        assertEquals("p3", child.getStringExtra(PaneActivity.EXTRA_PANE_ID))
        assertEquals("desk", child.getStringExtra(PaneActivity.EXTRA_HOST))
        assertEquals("work", child.getStringExtra(PaneActivity.EXTRA_SESSION))
    }

    private fun withWritableStrip(action: (PaneActivity, List<String>) -> Unit) {
        val app = context.applicationContext as CollieApplication
        val scope = Scope(host = "desk", session = "work")
        val writes = mutableListOf<String>()
        val api = object : CollieApi by UnavailableFixtureApi {
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(
                SnapshotResponse("connected", device = DeviceAuthorization(true, "fixture", true),
                    agents = listOf(pane("p1", "t1"), pane("p2", "t2")),
                    shellPanes = listOf(pane("p3", "t2").copy(kind = "shell", paneLabel = "Auxiliary")),
                    workspaces = listOf(WorkspaceSummary("w1", 1, "project", true, "t2", 2, 3, host = "desk")),
                    tabs = listOf(tab("t1", 1), tab("t2", 2, 2)), ts = System.currentTimeMillis()), 200)
            override suspend fun createTab(
                connection: Connection,
                scope: Scope,
                workspaceId: String,
                label: String?,
                cwd: String?,
            ): ApiResult<CreateResponse> {
                writes += "create:${scope.host}:${scope.session}:$workspaceId"
                val pane = CreatedPane("p4", workspaceId, "project", "t3", "/home/op/project")
                return ApiResult.Success(CreateResponse(ok = true, pane = pane), 200)
            }
            override suspend fun launchers(connection: Connection, scope: Scope) =
                ApiResult.Success(LaunchersResponse(listOf(Launcher("fixture --review", "Fixture command")), "/home/op"), 200)
            override suspend fun launch(connection: Connection, scope: Scope, command: String, besidePaneId: String?): ApiResult<CreateResponse> {
                writes += "launch:" + besidePaneId + ":" + command
                return ApiResult.Success(CreateResponse(ok = false, error = "Fixture refusal"), 200)
            }
            private fun record(value: String): ApiResult<ActionResponse> {
                writes += value
                return ApiResult.Success(ActionResponse(true), 200)
            }
            override suspend fun renameTab(connection: Connection, scope: Scope, tabId: String, label: String) =
                record("rename:" + tabId + ":" + label)
            override suspend fun renamePane(connection: Connection, address: PaneAddress, label: String) =
                record("rename:" + address.paneId + ":" + label)
            override suspend fun closeTab(connection: Connection, scope: Scope, tabId: String) = record("close:" + tabId)
            override suspend fun closePane(connection: Connection, address: PaneAddress) = record("close:" + address.paneId)
        }
        val owner = LegacyFixtureDependencies.captureOwner(app.container,
            Connection(CollieOrigin("https://pane-strip.fixture/"), "fixture", "fixture-token"), api)
        val intent = owner.envelope(NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = "p2")).putOn(paneIntent())
        val controller = Robolectric.buildActivity(PaneActivity::class.java, intent).create()
        val activity = controller.get()
        try {
            val repository = LegacyFixtureDependencies.activityBoundRepository(app.container, owner, activity)
            val actor = requireNotNull(repository.readContext(scope, "p2"))
            runBlocking { assertTrue(repository.snapshot(scope, actor) is ApiResult.Success) }
            assertTrue(repository.writesAllowed(scope, "p2"))
            renderActionsState(activity)
            action(activity, writes)
        } finally {
            controller.destroy()
            owner.remove()
        }
    }

    private fun renderActionsState(activity: PaneActivity, writable: Boolean = true) {
        val state = PaneUiState(
            loading = false,
            canWrite = writable,
            panes = listOf(pane("p1", "t1"), pane("p2", "t2"), pane("p3", "t2").copy(kind = "shell", paneLabel = "Auxiliary")),
            tabs = listOf(tab("t1", 1), tab("t2", 2, panes = 2)),
            mux = MuxConfigResponse(
                capabilities = mapOf(
                    "createTab" to true,
                    "renameTab" to true,
                    "closeTab" to true,
                    "renamePane" to true,
                    "closePane" to true,
                ),
            ),
        )
        PaneActivity::class.java.getDeclaredMethod("render", PaneUiState::class.java).apply {
            isAccessible = true
            invoke(activity, state)
        }
    }

    private fun button(dialog: CollieBottomSheetDialog, label: String): MaterialButton =
        descendants(requireNotNull(dialog.findViewById<View>(R.id.collie_sheet_content)))
            .filterIsInstance<MaterialButton>()
            .single { it.text.toString() == label }

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is android.view.ViewGroup) {
            for (index in 0 until root.childCount) yieldAll(descendants(root.getChildAt(index)))
        }
    }

    private fun paneIntent() = Intent(context, PaneActivity::class.java)
        .putExtra(PaneActivity.EXTRA_PANE_ID, "p2")
        .putExtra(PaneActivity.EXTRA_HOST, "desk")
        .putExtra(PaneActivity.EXTRA_SESSION, "work")
        .putExtra(PaneActivity.EXTRA_AGENT, "codex")

    private fun tab(id: String, number: Int, panes: Int = 1) =
        TabSummary(id, "w1", number, id, false, panes, "desk")

    private fun pane(id: String, tab: String) = PaneSummary(
        paneId = id,
        workspaceId = "w1",
        workspaceLabel = "project",
        workspaceNumber = 1,
        tabId = tab,
        agent = "codex",
        status = AgentStatus.IDLE,
        cwd = "/home/op/project",
        focused = id == "p2",
        tabLabel = tab,
        host = "desk",
        session = "work",
    )
}
