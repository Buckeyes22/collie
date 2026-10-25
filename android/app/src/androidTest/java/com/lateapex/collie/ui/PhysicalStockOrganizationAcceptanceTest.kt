package com.lateapex.collie.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.RadioButton
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withHint
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.CommittedConnectionSnapshot
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.network.PaneSummary
import com.lateapex.collie.network.SnapshotResponse
import com.lateapex.collie.network.TabSummary
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.hamcrest.Matchers.containsString
import java.util.UUID

/** Physical acceptance for ordinary stock UI organization. Every structural target is created by this test. */
@RunWith(AndroidJUnit4::class)
class PhysicalStockOrganizationAcceptanceTest {
    @get:org.junit.Rule val physicalOwnerRule = PhysicalFixturePaths.ownerRule()

    private data class Live(
        val app: CollieApplication,
        val repository: CollieRepository,
        val scope: Scope,
        val paneId: String,
        val root: String,
        val connection: Connection,
        val committed: CommittedConnectionSnapshot,
        val priorScope: Scope,
        val priorSubject: String?,
        val owner: PhysicalFixturePaths.Owner,
    )

    private data class CrewProfile(val app: CollieApplication, val repository: CollieRepository, val connection: Connection, val owner: PhysicalFixturePaths.Owner)

    private fun crewProfile(): CrewProfile {
        val args = InstrumentationRegistry.getArguments()
        val originInput = args.getString("liveOrigin")
        assumeTrue("liveOrigin was not supplied; Crew dashboard acceptance is opt-in", originInput != null)
        val origin = OriginValidator().requireValid(requireNotNull(originInput))
        assertEquals("Crew dashboard acceptance is pinned to the controlled completion Crew mount",
            OriginValidator().requireValid(REQUIRED_CREW_ORIGIN), origin)
        val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as CollieApplication
        assertTrue("Crew dashboard acceptance requires the isolated completion app", app.packageName.endsWith(".completiontest"))
        val owner = PhysicalFixturePaths.captureOwner(app, origin.value)
        val connection = PhysicalFixturePaths.connectionStore(app).connection.value
        assertTrue("The existing Crew acceptance pairing must remain installed", connection?.isPaired == true)
        assertEquals("The installed pairing must match the exact completion Crew origin", origin, connection?.origin)
        return CrewProfile(app, PhysicalFixturePaths.repository(app), requireNotNull(connection), owner)
    }

    private fun live(): Live {
        val args = InstrumentationRegistry.getArguments()
        val originInput = args.getString("liveOrigin")
        assumeTrue("liveOrigin was not supplied; stock organization acceptance is opt-in", originInput != null)
        assertFalse("Supplied liveOrigin must not be blank", originInput.isNullOrBlank())
        val origin = OriginValidator().requireValid(requireNotNull(originInput))
        assertEquals("Only the fixed stock completion HTTPS origin is accepted", OriginValidator().requireValid(REQUIRED_ORIGIN), origin)
        val paneId = args.getString("livePaneId")?.trim()
        assertTrue("Supply the existing disposable fixture pane", !paneId.isNullOrEmpty())
        assertTrue("Pane id must be bounded", requireNotNull(paneId).matches(Regex("[A-Za-z0-9:._-]{1,128}")))
        val root = args.getString("liveRepoPath")?.trim()
        assertTrue("Supply the owned dated Git fixture root", root?.matches(PhysicalFixturePaths.datedRootPattern) == true)

        val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as CollieApplication
        assertTrue("Stock organization acceptance requires the isolated completion app", app.packageName.endsWith(".completiontest"))
        val owner = PhysicalFixturePaths.captureOwner(app, origin.value)
        val repository = PhysicalFixturePaths.repository(app)
        val connection = PhysicalFixturePaths.connectionStore(app).connection.value
        assertTrue("The existing stock completion pairing must remain installed", connection?.isPaired == true)
        assertEquals("The installed pairing must match the exact completion origin", origin, connection?.origin)
        val committed = requireNotNull(PhysicalFixturePaths.connectionStore(app).captureCommitted())
        assertSame("The durable committed pairing must name the exact active connection", connection, committed.connection)
        assertTrue("The owned fixture requires a durable paired incarnation", committed.incarnationId != null)
        val scope = Scope(
            host = args.getString("liveHost")?.trim()?.takeIf(String::isNotEmpty),
            session = args.getString("liveSession")?.trim()?.takeIf(String::isNotEmpty),
        )
        val priorScope = repository.selectedScope.value
        val priorSubject = repository.readContext()?.key?.subjectIdentity
        assertEquals("The host-owned stock fixture must be selected in the native repository", scope, priorScope)
        val live = Live(app, repository, scope, requireNotNull(paneId), requireNotNull(root), requireNotNull(connection), committed, priorScope, priorSubject, owner)
        val actor = requireNotNull(repository.readContext(scope, paneId)) { "Existing fixture pane must have a current actor" }
        val snapshot = snapshot(live, actor)
        val target = exactPane(snapshot, scope, paneId)
        assertEquals("The existing fixture pane must be in its exact Git fixture root", root, target.cwd)
        assertTrue("Only a stock shell pane is a structural fixture", target.agent == "shell" || target.kind == "shell")
        assertTrue("Fixture actor must remain current after its inventory read", repository.isCurrent(actor))
        return live
    }

    /** Passive native navigation must preserve host focus; createTab is background, then explicit focus is user driven. */
    @Test
    fun nativeCreateBesideKeepsFocusUntilShowInTerminalAndClosesOnlyItsOwnTab() {
        val live = live()
        val initialActor = requireNotNull(live.repository.readContext(live.scope, live.paneId))
        val before = snapshot(live, initialActor)
        val target = exactPane(before, live.scope, live.paneId)
        val initialFocus = before.panes().filter(PaneSummary::focused).map(PaneSummary::paneId).toSet()
        assertEquals("Stock fixture must report one focused terminal pane before navigation", 1, initialFocus.size)
        val reservedBefore = before.panes()
            .associate { it.paneId to (it.workspaceId to it.tabId) }
        val originalTabIds = before.tabs.map(TabSummary::tabId).toSet()
        val originalTabLabels = before.tabs.associate { it.tabId to it.label }
        val originalPaneIds = before.panes().map(PaneSummary::paneId).toSet()
        assertEquals("The disposable fixture pane must be the actual focused pane before testing create-beside", setOf(live.paneId), initialFocus)
        assertTrue("The stock fixture must contain protected pre-existing panes", reservedBefore.isNotEmpty())

        val configResult = runBlocking { live.repository.config(live.scope, initialActor) }
        assertTrue("Live stock mux configuration must be available", configResult is ApiResult.Success)
        val mux = requireNotNull((configResult as ApiResult.Success).value.mux) { "The stock host must report its actual mux capabilities" }
        assertTrue("The stock API must positively declare createTab", mux.capabilities["createTab"] == true)
        assertTrue("The stock API must positively declare renameTab", mux.capabilities["renameTab"] == true)
        assertTrue("The stock API must positively declare closeTab", mux.capabilities["closeTab"] == true)
        assertTrue("Stock mux config actor must remain current", live.repository.isCurrent(initialActor))

        var createdPaneId: String? = null
        var createdTabId: String? = null
        try {
            ActivityScenario.launch<PaneActivity>(paneIntent(live, live.paneId, target.tabLabel, target.cwd)).use { originalScenario ->
                originalScenario.onActivity { PhysicalFixturePaths.assertActivityOwner(it, live.owner,
                    NavigationTarget(NavigationTargetKind.PANE, live.scope, subjectId = live.paneId), null) }
                await(originalScenario, "passive read-only pane navigation is live") { activity ->
                    val paneActor = live.repository.readContext(live.scope, live.paneId)
                    val cwd = activity.findViewById<TextView>(R.id.pane_cwd)?.text?.toString()
                    val create = activity.findViewById<View>(R.id.new_tab_button)
                    val reveal = activity.findViewById<View>(R.id.show_tabs_button)
                    paneActor != null && live.repository.isCurrent(paneActor) &&
                        uiPathMatches(live.root, cwd) &&
                        ((create?.isShown == true && create.isEnabled) || (reveal?.isShown == true && reveal.isEnabled))
                }
                originalScenario.onActivity { PhysicalFixturePaths.assertPaneActivityOwner(it, live.owner,
                    NavigationTarget(NavigationTargetKind.PANE, live.scope, subjectId = live.paneId)) }
                originalScenario.onActivity { activity ->
                    ensureTabStripVisible(activity)
                    assertTrue("Supported createTab must be exposed through the native New tab control",
                        activity.findViewById<View>(R.id.new_tab_button).isShown)
                }
                await(originalScenario, "loaded current pane exposes an enabled native New tab control") { activity ->
                    val actor = live.repository.readContext(live.scope, live.paneId)
                    actor != null && live.repository.isCurrent(actor) &&
                        activity.findViewById<View>(R.id.new_tab_button)?.let { it.isShown && it.isEnabled } == true
                }
                val afterPassiveNavigation = awaitSnapshot(live, live.paneId, "passive navigation preserves focus") { it.panes().any { pane -> pane.paneId == live.paneId } }
                assertEquals("Opening the native pane screen must not focus a terminal pane", initialFocus,
                    afterPassiveNavigation.panes().filter(PaneSummary::focused).map(PaneSummary::paneId).toSet())

                originalScenario.onActivity { activity ->
                    val create = activity.findViewById<View>(R.id.new_tab_button)
                    assertTrue("Native New tab control must be enabled for the existing fixture workspace", create.isEnabled)
                    assertTrue("New tab must use the actual native click handler", create.performClick())
                }
                val createdActivity = awaitResumedPane("created adjacent tab opens as a loaded current PaneActivity") {
                    val id = it.intent.getStringExtra(PaneActivity.EXTRA_PANE_ID)?.takeIf(String::isNotBlank)
                    val actor = id?.let { paneId -> live.repository.readContext(live.scope, paneId) }
                    val cwd = it.findViewById<TextView>(R.id.pane_cwd)?.text?.toString()
                    val create = it.findViewById<View>(R.id.new_tab_button)
                    val reveal = it.findViewById<View>(R.id.show_tabs_button)
                    id != null && id !in originalPaneIds && actor != null && live.repository.isCurrent(actor) &&
                        uiPathMatches(live.root, cwd) &&
                        ((create?.isShown == true && create.isEnabled) || (reveal?.isShown == true && reveal.isEnabled))
                }
                createdPaneId = requireNotNull(createdActivity.intent.getStringExtra(PaneActivity.EXTRA_PANE_ID))
                val afterCreate = awaitSnapshot(live, createdPaneId!!, "native createTab appears in fresh inventory") {
                    val panes = it.panes()
                    val new = panes.filter { pane -> pane.paneId !in originalPaneIds }
                    new.size == 1 && new.single().paneId == createdPaneId && it.tabs.any { tab -> tab.tabId !in originalTabIds }
                }
                val newPane = exactPane(afterCreate, live.scope, createdPaneId!!)
                assertTrue("Create must add exactly one tab without removing any existing pane",
                    afterCreate.panes().map(PaneSummary::paneId).toSet().containsAll(originalPaneIds))
                assertTrue("Create must preserve every pre-existing tab", afterCreate.tabs.map(TabSummary::tabId).toSet().containsAll(originalTabIds))
                assertEquals("Background create must leave the terminal's prior focus unchanged", initialFocus,
                    afterCreate.panes().filter(PaneSummary::focused).map(PaneSummary::paneId).toSet())
                assertFalse("New tab must not report focused before explicit action", newPane.focused)
                val newTab = afterCreate.tabs.single { it.tabId !in originalTabIds }
                assertEquals("Created shell must be the only pane in its own disposable tab", 1, newTab.paneCount)
                createdTabId = newTab.tabId
                assertEquals("Create-beside must keep the same stock workspace", target.workspaceId, newPane.workspaceId)
                assertEquals("The created pane must belong to its one new tab", newTab.tabId, newPane.tabId)
                assertTrue("The created pane must be in the fixture repository root", newPane.cwd == live.root)
                val ownedPaneId = requireNotNull(createdPaneId)
                val ownedTabId = requireNotNull(createdTabId)

                InstrumentationRegistry.getInstrumentation().runOnMainSync { ensureTabStripVisible(createdActivity) }
                awaitResumedPane("created pane exposes an enabled native New tab control") {
                    it.intent.getStringExtra(PaneActivity.EXTRA_PANE_ID) == ownedPaneId &&
                        it.findViewById<View>(R.id.new_tab_button)?.let { button -> button.isShown && button.isEnabled } == true
                }
                awaitCurrentTabChip(live, createdActivity, ownedPaneId)

                focusThroughNativePaneActions(createdActivity)
                val afterFocus = awaitSnapshot(live, ownedPaneId, "explicit Show in terminal moves focus to the created pane") {
                    it.panes().singleOrNull { pane -> pane.paneId == ownedPaneId }?.focused == true
                }
                assertEquals("Explicit focus must name only the test-created pane", setOf(ownedPaneId),
                    afterFocus.panes().filter(PaneSummary::focused).map(PaneSummary::paneId).toSet())

                val newLabel = "cc13-${UUID.randomUUID().toString().take(8)}"
                renameActiveTabThroughNativeUi(createdActivity, newTab, newLabel)
                val afterRename = awaitSnapshot(live, ownedPaneId, "actual native rename appears in upstream tab inventory") {
                    it.tabs.singleOrNull { tab -> tab.tabId == ownedTabId }?.label == newLabel
                }
                awaitCurrentTabChip(live, createdActivity, ownedPaneId)
                assertEquals("Rename must change only the created tab", newLabel,
                    afterRename.tabs.single { it.tabId == ownedTabId }.label)
                assertTrue("Rename must preserve all pre-existing tabs", afterRename.tabs.map(TabSummary::tabId).toSet().containsAll(originalTabIds))
                assertEquals("Rename must not change any pre-existing tab label", originalTabLabels,
                    afterRename.tabs.filter { it.tabId in originalTabIds }.associate { it.tabId to it.label })

                closeActiveTabThroughNativeUi(createdActivity, newLabel)
                val restoredPaneActivity = awaitResumedPane("closing the owned disposable tab returns to an existing fixture pane") {
                    it.intent.getStringExtra(PaneActivity.EXTRA_PANE_ID) in originalPaneIds
                }
                val afterClose = awaitSnapshot(live, live.paneId, "created tab is removed while fixture inventory survives") {
                    ownedTabId !in it.tabs.map(TabSummary::tabId) && ownedPaneId !in it.panes().map(PaneSummary::paneId)
                }
                assertTrue("Close must preserve all pre-existing pane IDs", afterClose.panes().map(PaneSummary::paneId).toSet().containsAll(originalPaneIds))
                assertTrue("Close must preserve all pre-existing tab IDs", afterClose.tabs.map(TabSummary::tabId).toSet().containsAll(originalTabIds))
                assertEquals("Close must preserve every pre-existing tab label", originalTabLabels,
                    afterClose.tabs.filter { it.tabId in originalTabIds }.associate { it.tabId to it.label })
                assertTrue("Close must return navigation to a pre-existing fixture pane",
                    restoredPaneActivity.intent.getStringExtra(PaneActivity.EXTRA_PANE_ID) in originalPaneIds)
                assertEquals("Test-created focus must not remain after its tab is closed", initialFocus,
                    afterClose.panes().filter(PaneSummary::focused).map(PaneSummary::paneId).toSet())
                assertEquals("Every pre-existing stock pane must retain its original workspace/tab address", reservedBefore,
                    afterClose.panes().filter { it.paneId in reservedBefore.keys }.associate { it.paneId to (it.workspaceId to it.tabId) })
            }
        } catch (failure: Throwable) {
            val inventory = awaitSnapshotOrNull(live, createdPaneId ?: live.paneId)
                ?: awaitSnapshotOrNull(live, live.paneId)
            Log.e(TAG, "stockOrganizationFailure=${failure::class.java.simpleName} createdPaneId=$createdPaneId createdTabId=$createdTabId " +
                "paneIds=${inventory?.panes()?.map(PaneSummary::paneId).orEmpty()} tabIds=${inventory?.tabs?.map(TabSummary::tabId).orEmpty()} " +
                "focusedPaneIds=${inventory?.panes()?.filter(PaneSummary::focused)?.map(PaneSummary::paneId).orEmpty()}")
            throw failure
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).singleOrNull()
                current?.finish()
                live.repository.selectSubject(live.priorScope, live.priorSubject)
            }
            assertTrue("Organization test must preserve the exact original pairing", PhysicalFixturePaths.connectionStore(live.app).connection.value === live.connection)
        }
    }

    /** Create, rename, and close exactly one disposable workspace through stock native controls. */
    @Test
    fun nativeDisposableWorkspaceCreateRenameClosePreservesOriginalCensus() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit nativeWorkspaceLifecycle=true is required for this workspace edit",
            args.getString("nativeWorkspaceLifecycle") == "true")
        val live = live()
        assertEquals("Workspace edits are confined to the original local stock fixture", Scope(), live.scope)
        val expectedOriginalTabs = requireNotNull(args.getString("expectedExistingTabCount")?.toIntOrNull()) {
            "Explicit expectedExistingTabCount is required with nativeWorkspaceLifecycle"
        }
        assertTrue("expectedExistingTabCount must be a bounded positive census", expectedOriginalTabs in 1..4096)
        val actor = requireNotNull(live.repository.readContext(live.scope, live.paneId))
        val before = snapshot(live, actor)
        assertEquals("The stock acceptance requires the explicitly supplied original tab count", expectedOriginalTabs, before.tabs.size)
        val expectedWorkspaces = requireNotNull(args.getString("expectedExistingWorkspaceCount")?.toIntOrNull()) {
            "Explicit expectedExistingWorkspaceCount is required with nativeWorkspaceLifecycle"
        }
        val expectedPanes = requireNotNull(args.getString("expectedExistingPaneCount")?.toIntOrNull()) {
            "Explicit expectedExistingPaneCount is required with nativeWorkspaceLifecycle"
        }
        assertTrue("expectedExistingWorkspaceCount must be a bounded positive census", expectedWorkspaces in 1..256)
        assertTrue("expectedExistingPaneCount must be a bounded positive census", expectedPanes in 1..4096)
        assertEquals(expectedWorkspaces, before.workspaces.size)
        assertEquals(expectedPanes, before.panes().size)
        val target = exactPane(before, live.scope, live.paneId)
        data class WorkspaceIdentity(
            val number: Int, val label: String, val focused: Boolean, val activeTabId: String,
            val tabCount: Int, val paneCount: Int, val repoRoot: String?, val folder: String?,
        )
        data class TabIdentity(val workspaceId: String, val number: Int, val label: String, val focused: Boolean, val paneCount: Int)
        data class PaneIdentity(val workspaceId: String, val tabId: String, val host: String?, val session: String?, val cwd: String, val agent: String, val label: String?, val focused: Boolean)
        fun workspaceFacts(value: SnapshotResponse) = value.workspaces.associate { item -> item.workspaceId to WorkspaceIdentity(
            item.number, item.label, item.focused, item.activeTabId, item.tabCount, item.paneCount, item.repoRoot, item.folder) }
        fun tabFacts(value: SnapshotResponse) = value.tabs.associate { item -> item.tabId to TabIdentity(
            item.workspaceId, item.number, item.label, item.focused, item.paneCount) }
        fun paneIdentities(value: SnapshotResponse) = value.panes().associate { pane ->
            pane.paneId to PaneIdentity(pane.workspaceId, pane.tabId, pane.host, pane.session, pane.cwd, pane.agent, pane.paneLabel, pane.focused)
        }
        val originalWorkspaces = workspaceFacts(before)
        val originalTabs = tabFacts(before)
        val originalPanes = paneIdentities(before)
        fun assertOriginalCensus(value: SnapshotResponse, checkpoint: String) {
            assertEquals("$checkpoint preserves every original workspace field including focus, active tab, and counts",
                originalWorkspaces, workspaceFacts(value).filterKeys { it in originalWorkspaces })
            assertEquals("$checkpoint preserves every original tab field including focus and pane count",
                originalTabs, tabFacts(value).filterKeys { it in originalTabs })
            assertEquals("$checkpoint preserves every original pane address and focus fact",
                originalPanes, paneIdentities(value).filterKeys { it in originalPanes })
        }
        fun assertOriginalPair(checkpoint: String) {
            assertSame("$checkpoint retains the exact original paired connection", live.connection,
                PhysicalFixturePaths.connectionStore(live.app).connection.value)
            assertEquals("$checkpoint retains the exact original committed pairing incarnation", live.committed,
                PhysicalFixturePaths.connectionStore(live.app).captureCommitted())
        }
        fun assertOriginalOwner(actor: ScopedReadContext, checkpoint: String) {
            assertOriginalPair(checkpoint)
            assertSame("$checkpoint actor uses the original connection", live.connection, actor.connection)
            assertEquals("$checkpoint read actor belongs to the original committed pairing", live.committed, actor.committedSnapshot)
            assertTrue("$checkpoint retains the current native UI/read actor", live.repository.isCurrent(actor))
        }
        fun assertSpaceOwner(activity: SpaceActivity, checkpoint: String) {
            val state = PhysicalFixturePaths.existingViewModel(activity, SpaceViewModel::class.java).state.value
            val currentActor = requireNotNull(state.originalReadContext) { "$checkpoint requires the current Space screen read actor" }
            assertEquals("$checkpoint Space actor is scoped to the exact original host/session", live.scope.host to live.scope.session,
                currentActor.key.host to currentActor.key.session)
            assertEquals("$checkpoint Space actor is scoped to the displayed original workspace", target.workspaceId,
                currentActor.key.subjectIdentity)
            assertTrue("$checkpoint Space screen must show admitted live writable content",
                state.paired && state.writeAuthorized && state.content?.workspace?.workspaceId == target.workspaceId &&
                    (state.readSource as? ReadSourceState.Live)?.key == currentActor.key)
            assertOriginalOwner(currentActor, checkpoint)
        }
        fun currentOrganizationActor(checkpoint: String): ScopedReadContext {
            val currentActor = requireNotNull(live.repository.readContext(live.scope)) {
                "$checkpoint requires the current native organization read actor"
            }
            assertOriginalOwner(currentActor, checkpoint)
            return currentActor
        }
        fun currentSnapshot(checkpoint: String, ready: (SnapshotResponse) -> Boolean): SnapshotResponse {
            val deadline = SystemClock.uptimeMillis() + WAIT_MS
            while (SystemClock.uptimeMillis() < deadline) {
                // Navigation legitimately retires earlier subjects. Retry only this read under the
                // current subject; never change selection or repeat any native mutation.
                assertOriginalPair(checkpoint)
                val currentActor = live.repository.readContext(live.scope)
                if (currentActor != null && live.repository.isCurrent(currentActor)) {
                    assertOriginalOwner(currentActor, checkpoint)
                    val result = runBlocking { live.repository.snapshot(live.scope, currentActor) }
                    assertOriginalPair(checkpoint)
                    if (live.repository.isCurrent(currentActor) && result is ApiResult.Success && ready(result.value)) return result.value
                }
                SystemClock.sleep(100)
            }
            throw AssertionError("Stock organization acceptance timed out: $checkpoint")
        }
        val originalFocused = before.panes().filter(PaneSummary::focused).map(PaneSummary::paneId).toSet()
        assertTrue("The fixture must report one original focused pane", originalFocused.size == 1)
        val configResult = runBlocking { live.repository.config(live.scope, actor) }
        assertTrue("Live stock workspace capabilities must be readable", configResult is ApiResult.Success)
        val mux = requireNotNull((configResult as ApiResult.Success).value.mux)
        assertTrue("The stock server must positively advertise native createSpace", mux.capabilities["createSpace"] == true)
        assertTrue("The stock server must positively advertise native workspaceRename", mux.capabilities["workspaceRename"] == true)
        assertTrue("The stock server must positively advertise native workspaceClose", mux.capabilities["workspaceClose"] == true)
        assertTrue("The original workspace actor must remain current", live.repository.isCurrent(actor))

        val ownedLabel = "cc13-workspace-${UUID.randomUUID().toString().take(8)}"
        val renamedLabel = "$ownedLabel-renamed"
        var ownedWorkspaceId: String? = null
        var ownedPaneId: String? = null
        var ownedWorkspaceNumber = -1
        var ownedWorkspaceTabs = -1
        var ownedWorkspacePanes = -1
        try {
            ActivityScenario.launch<SpaceActivity>(PhysicalFixturePaths.ownedIntent(
                SpaceActivity.intent(live.app, requireNotNull(before.workspaces.singleOrNull { it.workspaceId == target.workspaceId }), live.scope.session), live.owner,
                NavigationTarget(NavigationTargetKind.WORKSPACE, live.scope, workspaceId = target.workspaceId) )).use { space ->
                space.onActivity { PhysicalFixturePaths.assertActivityOwner(it, live.owner,
                    NavigationTarget(NavigationTargetKind.WORKSPACE, live.scope, workspaceId = target.workspaceId), null) }
                await(space, "existing fixture workspace exposes its enabled native New space control") { activity ->
                    activity.findViewById<TextView>(R.id.space_subtitle)?.isShown == true &&
                        descendants(activity.window.decorView).any { it.contentDescription == activity.getString(R.string.new_space) && it.isShown && it.isEnabled }
                }
                space.onActivity {
                    val accepted = requireNotNull(PhysicalFixturePaths.existingAcceptedActor(it, "renderedContext"))
                    PhysicalFixturePaths.assertActivityOwner(it, live.owner,
                        NavigationTarget(NavigationTargetKind.WORKSPACE, live.scope, workspaceId = target.workspaceId), accepted)
                }
                space.onActivity { activity -> assertSpaceOwner(activity, "Immediately before native New workspace") }
                onView(withContentDescription(live.app.getString(R.string.new_space))).perform(click())
                onView(withHint(R.string.space_label_optional)).inRoot(isDialog()).perform(scrollTo(), replaceText(ownedLabel))
                onView(withHint(R.string.space_directory_optional)).inRoot(isDialog()).perform(scrollTo(), replaceText(live.root))
                space.onActivity { activity -> assertSpaceOwner(activity, "Immediately before native Create workspace") }
                onView(withText(R.string.action_create)).inRoot(isDialog()).perform(click())
                val createdPane = awaitResumedPane("native New space returns one newly created owned shell pane") {
                    val id = it.intent.getStringExtra(PaneActivity.EXTRA_PANE_ID)?.takeIf(String::isNotBlank)
                    id != null && id !in originalPanes && live.repository.readContext(live.scope, id)?.let(live.repository::isCurrent) == true
                }
                ownedPaneId = requireNotNull(createdPane.intent.getStringExtra(PaneActivity.EXTRA_PANE_ID))
                val afterCreate = currentSnapshot("native workspace creation is visible in the official census") {
                    it.workspaces.count { workspace -> workspace.workspaceId !in originalWorkspaces } == 1 &&
                        it.panes().count { pane -> pane.paneId !in originalPanes } == 1
                }
                val newWorkspace = afterCreate.workspaces.single { it.workspaceId !in originalWorkspaces }
                ownedWorkspaceId = newWorkspace.workspaceId
                ownedWorkspaceNumber = newWorkspace.number
                ownedWorkspaceTabs = newWorkspace.tabCount
                ownedWorkspacePanes = newWorkspace.paneCount
                assertEquals("The exact requested label must name the only created workspace", ownedLabel, newWorkspace.label)
                assertEquals("The native create must create one owned tab only", 1, newWorkspace.tabCount)
                assertEquals("The native create must create one owned pane only", 1, newWorkspace.paneCount)
                assertEquals("Create adds exactly one owned tab", 1, afterCreate.tabs.count { it.tabId !in originalTabs })
                assertEquals("Create adds exactly one owned pane", 1, afterCreate.panes().count { it.paneId !in originalPanes })
                val created = afterCreate.panes().single { it.paneId == ownedPaneId }
                assertEquals("The new pane must belong to the newly created workspace", ownedWorkspaceId, created.workspaceId)
                assertEquals("The disposable workspace must use the supplied fixture root", live.root, created.cwd)
                assertTrue("The sole new pane must be the ordinary workspace shell", created.agent == "shell" || created.kind == "shell")
                assertOriginalCensus(afterCreate, "Create")
            }

            val workspaceId = requireNotNull(ownedWorkspaceId)
            val paneId = requireNotNull(ownedPaneId)
            ActivityScenario.launch<OrganizeSpacesActivity>(PhysicalFixturePaths.ownedIntent(
                OrganizeSpacesActivity.intent(live.app, live.scope), live.owner, NavigationTarget(NavigationTargetKind.ORGANIZE, live.scope))).use { organize ->
                organize.onActivity { PhysicalFixturePaths.assertActivityOwner(it, live.owner,
                    NavigationTarget(NavigationTargetKind.ORGANIZE, live.scope), null) }
                fun ownedWorkspaceSummary(activity: OrganizeSpacesActivity, label: String): TextView? =
                    descendants(activity.window.decorView).filterIsInstance<TextView>().singleOrNull { text ->
                        text.text.toString() == activity.getString(R.string.organization_workspace_summary,
                            ownedWorkspaceNumber, label, ownedWorkspaceTabs, ownedWorkspacePanes)
                    }
                await(organize, "native organization shows the exact disposable workspace and its sole pane") { activity ->
                    ownedWorkspaceSummary(activity, ownedLabel) != null
                }
                organize.onActivity {
                    val accepted = requireNotNull(PhysicalFixturePaths.existingAcceptedActor(it, "context"))
                    PhysicalFixturePaths.assertActivityOwner(it, live.owner,
                        NavigationTarget(NavigationTargetKind.ORGANIZE, live.scope), accepted)
                }
                organize.onActivity { activity ->
                    val summary = requireNotNull(ownedWorkspaceSummary(activity, ownedLabel))
                    val card = summary.parent as ViewGroup
                    val rename = descendants(card).filterIsInstance<MaterialButton>().single { it.text.toString() == activity.getString(R.string.organization_rename) }
                    assertTrue("Rename must target only the census-identified new workspace row", rename.isEnabled && rename.performClick())
                }
                onView(isAssignableFrom(EditText::class.java)).inRoot(isDialog()).perform(replaceText(renamedLabel))
                currentOrganizationActor("Immediately before native workspace rename")
                onView(withText(R.string.organization_save)).inRoot(isDialog()).perform(click())
                val afterRename = currentSnapshot("native workspace rename updates the real census") {
                    it.workspaces.singleOrNull { workspace -> workspace.workspaceId == workspaceId }?.label == renamedLabel
                }
                assertEquals("Rename must preserve the exact new workspace ID and sole owned pane", 1,
                    afterRename.panes().count { it.workspaceId == workspaceId && it.paneId == paneId })
                assertOriginalCensus(afterRename, "Rename")
                val beforeClose = currentSnapshot("fresh census confirms the owned workspace is still exactly one tab and one pane") {
                    it.workspaces.singleOrNull { workspace -> workspace.workspaceId == workspaceId && workspace.label == renamedLabel &&
                        workspace.tabCount == 1 && workspace.paneCount == 1 } != null &&
                        it.tabs.count { tab -> tab.workspaceId == workspaceId } == 1 &&
                        it.panes().count { pane -> pane.workspaceId == workspaceId && pane.paneId == paneId } == 1
                }
                assertOriginalCensus(beforeClose, "Immediately before close")
                assertEquals("The one new workspace remains exactly one tab and one pane immediately before close", 1,
                    beforeClose.tabs.count { it.workspaceId == workspaceId })
                assertEquals("The sole disposable pane remains the exact owned pane immediately before close", setOf(paneId),
                    beforeClose.panes().filter { it.workspaceId == workspaceId }.map { it.paneId }.toSet())
                await(organize, "native organization renders the acknowledged renamed workspace before Close") { activity ->
                    ownedWorkspaceSummary(activity, renamedLabel) != null
                }
                currentOrganizationActor("Immediately before native workspace close")
                organize.onActivity { activity ->
                    val summary = requireNotNull(ownedWorkspaceSummary(activity, renamedLabel))
                    val card = summary.parent as ViewGroup
                    val close = descendants(card).filterIsInstance<MaterialButton>().single { it.text.toString() == activity.getString(R.string.organization_close) }
                    assertTrue("Close must target only the exact renamed disposable workspace", close.isEnabled && close.performClick())
                }
                currentOrganizationActor("Immediately before exact owned workspace close confirmation")
                // A one-tab fresh census must present the exact workspace plan, never group-close review.
                onView(withText(R.string.organization_close_title)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withText(containsString(renamedLabel))).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withText(R.string.organization_close_confirm)).inRoot(isDialog()).perform(click())
                val afterClose = currentSnapshot("native close removes only the owned disposable workspace and pane") {
                    it.workspaces.none { workspace -> workspace.workspaceId == workspaceId } &&
                        it.panes().none { pane -> pane.workspaceId == workspaceId || pane.paneId == paneId }
                }
                assertEquals("Close must restore the exact original workspace census", originalWorkspaces, workspaceFacts(afterClose))
                assertEquals("Close must restore the full original tab census, labels, owners, and focus", originalTabs, tabFacts(afterClose))
                assertEquals("Close must preserve every original pane identity, address, and focus", originalPanes, paneIdentities(afterClose))
                assertEquals("Closing the explicitly created workspace must restore original terminal focus", originalFocused,
                    afterClose.panes().filter(PaneSummary::focused).map(PaneSummary::paneId).toSet())
            }
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).singleOrNull()?.finish()
                live.repository.selectSubject(live.priorScope, live.priorSubject)
            }
            assertTrue("Workspace lifecycle acceptance must preserve the exact original pairing",
                PhysicalFixturePaths.connectionStore(live.app).connection.value === live.connection)
        }
    }

    /** Dashboard host/session selectors must persist actual reachable peer scope through recreation/reopen. */
    @Test
    fun nativeDashboardSelectsRealCrewHostAndNamedSessionAcrossReopen() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit nativeDashboardCrewScope=true is required for this read-only scope selection",
            args.getString("nativeDashboardCrewScope") == "true")
        val (app, repository, connection, owner) = crewProfile()
        val committed = requireNotNull(PhysicalFixturePaths.connectionStore(app).captureCommitted())
        assertSame("The committed Crew pairing names the exact active connection", connection, committed.connection)
        assertTrue("Crew navigation requires the original durable incarnation", committed.incarnationId != null)
        val navigation = app.container.dashboardNavigation
        val originalNavigation = navigation.capture()
        val originalDashboardScope = originalNavigation.scopes[owner.serverId] ?: Scope()
        val originalLegacyDashboardScope = app.container.nativePreferences.dashboardScope
        val originalScope = repository.selectedScope.value
        var latestOwnedNavigationRevision: Long? = null
        val priorSubject = repository.readContext()?.key?.subjectIdentity
        val expectedHostId = requireNotNull(args.getString("expectedCrewHostId")?.takeIf(String::isNotBlank)) {
            "Explicit expectedCrewHostId is required with nativeDashboardCrewScope"
        }
        val expectedSession = requireNotNull(args.getString("expectedCrewSessionName")?.takeIf(String::isNotBlank)) {
            "Explicit expectedCrewSessionName is required with nativeDashboardCrewScope"
        }
        assertTrue("Scope selection must begin from the exact original Crew pairing",
            PhysicalFixturePaths.connectionStore(app).connection.value === connection)
        // Snapshot breadth applies to one host; peers stay narrow when host is absent.
        val censusScope = Scope(host = expectedHostId, viewAll = true)
        val globalActor = requireNotNull(repository.readContext(censusScope)) { "The real all-sessions dashboard census actor is required" }
        val globalResult = runBlocking { repository.snapshot(censusScope, globalActor) }
        assertTrue("The official all-sessions snapshot must report real peer hosts and sessions", globalResult is ApiResult.Success)
        assertSame("Crew census keeps the original connection", connection, PhysicalFixturePaths.connectionStore(app).connection.value)
        assertEquals("Crew census keeps the original committed incarnation", committed, PhysicalFixturePaths.connectionStore(app).captureCommitted())
        assertEquals("Crew census actor belongs to the original committed incarnation", committed, globalActor.committedSnapshot)
        val global = (globalResult as ApiResult.Success).value
        val peer = requireNotNull(global.servers.orEmpty().singleOrNull { it.id == expectedHostId }) {
            "The supplied Crew peer host must occur exactly once in the live server census"
        }
        assertFalse("The selected Crew peer must be an actual non-lead host", peer.isLead)
        assertTrue("The selected Crew peer must be reachable for native host selection", peer.reachable)
        val sessions = global.sessions.filter { it.host == expectedHostId && it.reachable }
        assertTrue("The actual Crew peer must report at least two reachable sessions", sessions.map { it.name }.distinct().size >= 2)
        val targetSession = requireNotNull(sessions.singleOrNull { it.name == expectedSession && !it.isPrimary }) {
            "The expected named session must be an actual reachable non-primary peer session"
        }
        assertTrue("The named Crew session must already contain a genuine live pane",
            (global.agents + global.shellPanes).any { it.host == expectedHostId && it.session == targetSession.name })
        assertTrue("The original read actor must remain current after checking the official census", repository.isCurrent(globalActor))
        fun hasCurrentLiveRead(activity: DashboardActivity, scope: Scope): Boolean {
            val state = PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java).state.value
            val actor = state.originalReadContext
            return state.savedCopy == null && state.lastSuccessAt != null && actor != null &&
                actor.key.host == scope.host && actor.key.session == scope.session && PhysicalFixturePaths.isCurrentActivityActor(activity, actor) &&
                PhysicalFixturePaths.connectionStore(app).connection.value === connection &&
                PhysicalFixturePaths.connectionStore(app).captureCommitted() == committed && actor.committedSnapshot == committed
        }

        fun assertPeerScope(activity: DashboardActivity, scope: Scope) {
            val model = PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java)
            val accepted = requireNotNull(model.state.value.originalReadContext)
            PhysicalFixturePaths.assertActivityOwner(activity, owner,
                NavigationTarget(NavigationTargetKind.SERVER_HOME, originalDashboardScope), accepted, scope)
            assertEquals("Normal dashboard selection must update the repository scope exactly", scope, model.currentScope)
            val host = activity.findViewById<View>(R.id.host_switcher)
            val session = activity.findViewById<TextView>(R.id.session_switcher)
            assertTrue("Actual Crew peer must be the visible selected host", host?.isShown == true)
            assertEquals("Dashboard must display the selected Crew peer's reported server name", peer.name.ifBlank { peer.id }, (host as? TextView)?.text?.toString())
            assertTrue("The exact named session selector must be visible", session?.isShown == true)
            assertEquals("Dashboard must display the exact server-reported session name", expectedSession, session.text.toString())
            val state = model.state.value
            assertTrue("The dashboard must use a fresh current read for the exact Crew scope", hasCurrentLiveRead(activity, scope))
            val snapshot = state.snapshot
            assertTrue("Reopened dashboard must display an actual pane from the selected Crew host/session",
                snapshot != null && (snapshot.agents + snapshot.shellPanes).any { it.host == expectedHostId && it.session == expectedSession })
        }
        fun awaitPeerScope(scenario: ActivityScenario<DashboardActivity>, scope: Scope, checkpoint: String) =
            await(scenario, checkpoint) { activity ->
                val model = PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java)
                model.currentScope == scope && hasCurrentLiveRead(activity, scope) &&
                    navigation.capture().scopes[owner.serverId] == scope &&
                    activity.findViewById<View>(R.id.host_switcher)?.isShown == true &&
                    activity.findViewById<View>(R.id.session_switcher)?.let { it.isShown && (it as? TextView)?.text?.toString() == expectedSession } == true &&
                    model.state.value.snapshot?.let { snap -> (snap.agents + snap.shellPanes).any { it.host == expectedHostId && it.session == expectedSession } } == true
            }

        try {
            ActivityScenario.launch<DashboardActivity>(dashboardIntent(app, owner, originalDashboardScope)).use { dashboard ->
                dashboard.onActivity { PhysicalFixturePaths.assertActivityOwner(it, owner,
                    NavigationTarget(NavigationTargetKind.SERVER_HOME, originalDashboardScope), null) }
                await(dashboard, "current live stock dashboard is ready in the original supplied scope") { activity ->
                    val model = PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java)
                    model.currentScope == originalDashboardScope && hasCurrentLiveRead(activity, originalDashboardScope) &&
                        navigation.capture().scopes[owner.serverId] == originalDashboardScope &&
                        model.state.value.snapshot?.servers?.any { it.id == expectedHostId } == true
                }
                onView(withId(R.id.host_switcher)).perform(click())
                onView(withText(peer.name.ifBlank { peer.id })).inRoot(isDialog()).perform(click())
                val hostScope = Scope(host = expectedHostId)
                await(dashboard, "normal host selector loads the exact peer and its ready real session selector") { activity ->
                    val model = PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java)
                    val selector = activity.findViewById<View>(R.id.session_switcher)
                    val sessions = model.state.value.snapshot?.sessions.orEmpty()
                        .filter { it.host == expectedHostId && it.reachable }
                    model.currentScope == hostScope && hasCurrentLiveRead(activity, hostScope) &&
                        selector != null && selector.isShown && selector.isEnabled && selector.isLaidOut &&
                        !selector.isLayoutRequested && selector.width > 0 && selector.height > 0 &&
                        sessions.map { it.name }.distinct().size >= 2 &&
                        sessions.singleOrNull { it.name == expectedSession && !it.isPrimary } != null
                }
                val hostNavigation = navigation.capture()
                assertEquals("The native host selector persists the scope under the captured saved server ID", hostScope,
                    hostNavigation.scopes[owner.serverId])
                assertTrue("The test owns only the exact revision committed by its UI host selection",
                    hostNavigation.revision > originalNavigation.revision)
                latestOwnedNavigationRevision = hostNavigation.revision
                onView(withId(R.id.session_switcher)).perform(click())
                onView(withText(expectedSession)).inRoot(isDialog()).perform(click())
                val selected = Scope(host = expectedHostId, session = expectedSession)
                awaitPeerScope(dashboard, selected, "normal session selector selects the exact genuinely reported named peer session")
                val selectedNavigation = navigation.capture()
                assertEquals("The native session selector persists the exact per-server host/session hint", selected,
                    selectedNavigation.scopes[owner.serverId])
                assertTrue("The per-server hint remains at the revision owned by this test", selectedNavigation.revision >= requireNotNull(latestOwnedNavigationRevision))
                latestOwnedNavigationRevision = selectedNavigation.revision
                dashboard.recreate()
                awaitPeerScope(dashboard, selected, "activity recreation restores the exact selected host/session and live pane")
            }
            val reopenedScope = requireNotNull(navigation.capture().scopes[owner.serverId])
            assertEquals("Fresh Dashboard launch must consume the exact persisted per-server hint", Scope(host = expectedHostId, session = expectedSession), reopenedScope)
            ActivityScenario.launch<DashboardActivity>(dashboardIntent(app, owner, reopenedScope)).use { reopened ->
                reopened.onActivity { PhysicalFixturePaths.assertActivityOwner(it, owner,
                    NavigationTarget(NavigationTargetKind.SERVER_HOME, reopenedScope), null) }
                awaitPeerScope(reopened, Scope(host = expectedHostId, session = expectedSession),
                    "fresh dashboard launch restores the actual selected Crew peer and named session")
                reopened.onActivity { assertPeerScope(it, Scope(host = expectedHostId, session = expectedSession)) }
            }
        } finally {
            val latestNavigation = navigation.capture()
            val ownedRevision = latestOwnedNavigationRevision
            if (ownedRevision != null && latestNavigation.revision == ownedRevision) {
                when (val restore = navigation.rememberScope(ownedRevision, owner.serverId, originalDashboardScope)) {
                    is com.lateapex.collie.data.NavigationMutationResult.Committed -> {
                        assertEquals("Revision-CAS restoration restores this server's original scope hint", originalDashboardScope,
                            navigation.capture().scopes[owner.serverId])
                    }
                    is com.lateapex.collie.data.NavigationMutationResult.Conflict -> {
                        assertEquals("A newer operator navigation revision is left untouched", restore.current,
                            navigation.capture())
                    }
                }
            } else if (latestNavigation.revision != originalNavigation.revision) {
                assertTrue("Concurrent navigation state is preserved when this test no longer owns its exact revision",
                    latestNavigation.revision > (ownedRevision ?: originalNavigation.revision))
            }
            repository.selectSubject(originalScope, priorSubject)
            assertEquals("Legacy global dashboard preferences remain unchanged", originalLegacyDashboardScope,
                app.container.nativePreferences.dashboardScope)
            assertSame("Dashboard scope selection must preserve the exact original pairing", connection, PhysicalFixturePaths.connectionStore(app).connection.value)
            assertEquals("Crew navigation must preserve the exact original committed incarnation", committed,
                PhysicalFixturePaths.connectionStore(app).captureCommitted())
        }
    }

    /** A real removed peer session never redirects its retained pane actor to the primary. */
    @Test
    fun nativeCrewGoneSessionRefusesRetainedPaneWithoutPrimaryRedirect() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit nativeCrewGoneSession=true is required", args.getString("nativeCrewGoneSession") == "true")
        val (app, repository, connection, owner) = crewProfile()
        val committed = requireNotNull(PhysicalFixturePaths.connectionStore(app).captureCommitted())
        val navigation = app.container.dashboardNavigation
        val originalNavigation = navigation.capture()
        val savedDashboardScope = originalNavigation.scopes[owner.serverId] ?: Scope()
        var latestOwnedNavigationRevision: Long? = null
        assertSame(connection, committed.connection)
        assertTrue("The original Crew pairing must have durable custody", committed.incarnationId != null)
        val host = requireNotNull(args.getString("expectedCrewHostId"))
        val session = requireNotNull(args.getString("expectedCrewSessionName"))
        assertEquals("Only the owned acceptance peer may be retired", "qa-lead", host)
        assertEquals("Only the owned extra acceptance session may disappear", "cc13-crew-extra", session)
        val paneId = "w1:p1"
        val scope = Scope(host = host, session = session)
        val address = PaneAddress(scope, paneId)
        val primary = PaneAddress(Scope(host = host), paneId)
        fun samePair() {
            assertSame("The same paired connection must remain installed", connection, PhysicalFixturePaths.connectionStore(app).connection.value)
            assertEquals("The original committed incarnation must remain unchanged", committed, PhysicalFixturePaths.connectionStore(app).captureCommitted())
        }
        val censusScope = Scope(host = host, viewAll = true)
        val censusActor = requireNotNull(repository.readContext(censusScope))
        val censusResult = runBlocking { repository.snapshot(censusScope, censusActor) }
        assertTrue("The actual peer census must be live", censusResult is ApiResult.Success)
        assertTrue(repository.isCurrent(censusActor))
        samePair()
        val census = (censusResult as ApiResult.Success).value
        val lead = requireNotNull(census.servers.orEmpty().singleOrNull { it.isLead && it.reachable })
        assertEquals("The other owned Crew member remains lead", "qa-deputy", lead.id)
        assertTrue(census.servers.orEmpty().single { it.id == host }.reachable)
        assertTrue(census.sessions.any { it.host == host && it.name == session && !it.isPrimary && it.reachable })
        val primarySession = census.sessions.single { it.host == host && it.isPrimary && it.reachable }.name
        val target = requireNotNull(census.panes().singleOrNull { it.host == host && it.session == session && it.paneId == paneId })
        assertTrue("The primary has the same local pane id, making redirection observable",
            census.panes().any { it.host == host && it.session == primarySession && it.paneId == paneId })
        val intent = Intent(app, PaneActivity::class.java)
            .putExtra(PaneActivity.EXTRA_PANE_ID, paneId)
            .putExtra(PaneActivity.EXTRA_HOST, host)
            .putExtra(PaneActivity.EXTRA_SESSION, session)
            .putExtra(PaneActivity.EXTRA_AGENT, target.agent)
            .putExtra(PaneActivity.EXTRA_TITLE, "Owned Crew session disappearance")
            .putExtra(PaneActivity.EXTRA_CWD, target.cwd)
        try {
            ActivityScenario.launch<PaneActivity>(PhysicalFixturePaths.ownedIntent(intent, owner,
                NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = paneId))).use { pane ->
                pane.onActivity { PhysicalFixturePaths.assertActivityOwner(it, owner,
                    NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = paneId), null) }
                await(pane, "exact named peer pane has a fresh live read and admitted composer") { activity ->
                    val state = PhysicalFixturePaths.existingViewModel(activity, PaneViewModel::class.java).state.value
                    val actor = state.paneReadContext
                    actor != null && PhysicalFixturePaths.isCurrentActivityActor(activity, actor) && actor.committedSnapshot == committed &&
                        actor.requestScope == scope && actor.key.subjectIdentity == paneId && state.savedCopy == null &&
                        state.lastSuccessAt != null && state.pane?.paneId == paneId &&
                        PaneWriteGate.block(address, state) == null && activity.findViewById<View>(R.id.reply_input).isEnabled
                }
                pane.onActivity { PhysicalFixturePaths.assertPaneActivityOwner(it, owner,
                    NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = paneId)) }
                lateinit var retained: ScopedReadContext
                lateinit var retainedModel: PaneViewModel
                lateinit var retainedActivity: PaneActivity
                lateinit var retainedRepository: com.lateapex.collie.data.CollieRepository
                pane.onActivity { activity ->
                    retainedActivity = activity
                    retainedRepository = PhysicalFixturePaths.existingActivityDestination(activity).repository
                    retainedModel = PhysicalFixturePaths.existingViewModel(activity, PaneViewModel::class.java)
                    retained = requireNotNull(retainedModel.state.value.paneReadContext)
                }
                fun primaryRead(): com.lateapex.collie.network.PaneReadResponse {
                    val actor = requireNotNull(repository.readContext(primary.scope, paneId))
                    val result = runBlocking { repository.readPane(primary, markSeen = false, conditional = false, expectedContext = actor) }
                    assertTrue("The actual primary pane remains readable without writing", result is ApiResult.Success)
                    assertTrue(repository.isCurrent(actor))
                    samePair()
                    return (result as ApiResult.Success).value.pane
                }
                val primaryBefore = primaryRead()
                assertTrue("The exact named UI actor remains current before external retirement", retainedRepository.isCurrent(retained))
                instrumentation.sendStatus(2, android.os.Bundle().apply {
                    putString("nativeCrewGoneSession", "READY_REAL_NAMED_PANE")
                    putString("nativeCrewGoneHost", host)
                    putString("nativeCrewGoneSessionName", session)
                    putString("nativeCrewGonePane", paneId)
                })
                var gone: com.lateapex.collie.network.ApiFailure.Http? = null
                val deadline = SystemClock.uptimeMillis() + WAIT_MS
                while (gone == null && SystemClock.uptimeMillis() < deadline) {
                    samePair()
                    // Ordinary recovery may already have retired the pane actor. A new READ actor
                    // still names only the exact missing session; it never substitutes the primary.
                    val readActor = requireNotNull(repository.readContext(scope, paneId))
                    assertEquals(scope, readActor.requestScope)
                    assertEquals(committed, readActor.committedSnapshot)
                    val read = runBlocking { repository.readPane(address, markSeen = false, conditional = false, expectedContext = readActor) }
                    val failure = (read as? ApiResult.Failure)?.error as? com.lateapex.collie.network.ApiFailure.Http
                    if (failure?.status == 404 && failure.code == "session.unknown") gone = failure
                    else SystemClock.sleep(250)
                }
                val refusal = requireNotNull(gone) { "The parent must stop only the owned extra daemon after READY; its actual read must become session.unknown/404" }
                var recovered = false
                var recoveryDiagnostic = "No recovered dashboard observed"
                val recoveryDeadline = SystemClock.uptimeMillis() + WAIT_MS
                while (!recovered && SystemClock.uptimeMillis() < recoveryDeadline) {
                    instrumentation.runOnMainSync {
                        val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
                        val main = lifecycle.getActivitiesInStage(Stage.RESUMED).filterIsInstance<DashboardActivity>().singleOrNull()
                        val livePane = listOf(Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)
                            .flatMap { lifecycle.getActivitiesInStage(it) }.filterIsInstance<PaneActivity>()
                            .any { !it.isDestroyed && !it.isFinishing }
                        val model = main?.let { PhysicalFixturePaths.existingViewModel(it, MainViewModel::class.java) }
                        val state = model?.state?.value
                        val actor = model?.originalContext
                        val snapshot = state?.snapshot
                        val error = main?.findViewById<TextView>(R.id.error_text)
                        val visibleFailure = state != null && state.snapshotFailed && !state.error.isNullOrBlank() &&
                            error?.isShown == true && error.text.toString() == state.error
                        // A named peer snapshot can be a live scoped-empty200 after its session
                        // disappears. That is unavailable, not a fabricated dashboard HTTP error.
                        val scopedEmpty = state != null && state.savedCopy == null && state.lastSuccessAt != null &&
                            state.originalReadContext?.let { it.requestScope == scope && PhysicalFixturePaths.isCurrentActivityActor(requireNotNull(main), it) } == true &&
                            snapshot != null && snapshot.sessions.none { it.host == host && it.name == session && it.reachable } &&
                            snapshot.panes().none { it.host == host && it.session == session }
                        val dashboardScope = model?.currentScope
                        // A new Main restores its saved dashboard scope; a validating retained Main
                        // may resolve the now-missing session to that host's primary. Both are READ
                        // navigation. Neither may reopen a pane or reuse its retired subject actor.
                        // The fresh snapshot's server/session roster is global even when its panes
                        // are scoped, so it supplies the same fields the shipping resolver reads.
                        val restoredScope = snapshot?.let { DashboardScopePersistence.validate(savedDashboardScope, it) }
                        val resolvedGoneScope = snapshot?.let { DashboardScopePersistence.validate(scope, it) }
                        val freshDashboard = dashboardScope != null && state != null && state.savedCopy == null &&
                            state.lastSuccessAt != null && state.originalReadContext?.let {
                                it.requestScope == dashboardScope && PhysicalFixturePaths.isCurrentActivityActor(requireNotNull(main), it)
                            } == true
                        val supportedReadNavigation = dashboardScope == scope && (visibleFailure || scopedEmpty) ||
                            freshDashboard && (dashboardScope == restoredScope || dashboardScope == resolvedGoneScope)
                        val currentDashboardActor = dashboardScope != null && state != null && state.savedCopy == null && actor != null &&
                            actor.requestScope == dashboardScope && actor.key.host == dashboardScope.host &&
                            actor.key.session == dashboardScope.session && actor.key.subjectIdentity == null &&
                            actor.committedSnapshot == committed && actor.navigationGeneration != retained.navigationGeneration &&
                            main != null && PhysicalFixturePaths.isCurrentActivityActor(main, actor)
                        val retired = retainedRepository.isActorRetired(retained)
                        // This inactive model can retain an old immutable UI state after onCleared;
                        // its gate label is diagnostic only. Retirement and lifecycle own admission.
                        val oldGate = PaneWriteGate.block(address, retainedModel.state.value)?.javaClass?.simpleName ?: "none"
                        recoveryDiagnostic = "mainScope=${dashboardScope?.host ?: "lead"}/${dashboardScope?.session ?: "primary"}" +
                            " currentActor=$currentDashboardActor freshDashboard=$freshDashboard" +
                            " destroyed=${retainedActivity.isDestroyed} noLivePane=${!livePane} retired=$retired" +
                            " oldGate=$oldGate supportedReadNavigation=$supportedReadNavigation"
                        recovered = retainedActivity.isDestroyed && !livePane && currentDashboardActor && retired && supportedReadNavigation
                    }
                    if (!recovered) SystemClock.sleep(100)
                }
                if (!recovered) Log.i(TAG, "Crew gone-session recovery: $recoveryDiagnostic")
                assertTrue("Normal closed-pane recovery must retire the pane and use a fresh declared dashboard read scope without a fallback pane: $recoveryDiagnostic", recovered)
                assertEquals("The real missing-session read is independently refused", 404, refusal.status)
                val primaryAfter = primaryRead()
                assertEquals("A gone named session must not alter the colliding primary pane", primaryBefore.text, primaryAfter.text)
                assertEquals("No terminal bytes may advance the primary pane revision", primaryBefore.revision, primaryAfter.revision)
                assertTrue("The retired actor remains bound to the original named scope", retained.requestScope == scope && retainedRepository.isActorRetired(retained))
                samePair()
                instrumentation.sendStatus(2, android.os.Bundle().apply {
                    putString("nativeCrewGoneSession", "ACTUAL_SESSION_UNKNOWN_SAFE_PANE_EVICTION_PRIMARY_UNCHANGED")
                })
            }
        } finally {
            // Leave through the ordinary dashboard host selector after the negative assertions.
            try {
                ActivityScenario.launch<DashboardActivity>(dashboardIntent(app, owner, savedDashboardScope)).use { dashboard ->
                    dashboard.onActivity { PhysicalFixturePaths.assertActivityOwner(it, owner,
                        NavigationTarget(NavigationTargetKind.SERVER_HOME, savedDashboardScope), null) }
                    await(dashboard, "the normal dashboard offers the actual Crew lead") { activity ->
                        activity.findViewById<View>(R.id.host_switcher)?.isShown == true &&
                            PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java).state.value.snapshot?.servers?.any { it.id == lead.id } == true
                    }
                    dashboard.onActivity { PhysicalFixturePaths.assertDashboardActivityOwner(it, owner,
                        NavigationTarget(NavigationTargetKind.SERVER_HOME, savedDashboardScope)) }
                    onView(withId(R.id.host_switcher)).perform(click())
                    onView(withText(lead.name.ifBlank { lead.id })).inRoot(isDialog()).perform(click())
                    await(dashboard, "ordinary host selection returns to the current lead primary session") { activity ->
                        val model = PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java)
                        val actor = model.state.value.originalReadContext
                        model.currentScope == Scope() && model.state.value.savedCopy == null &&
                            model.state.value.lastSuccessAt != null && actor != null && PhysicalFixturePaths.isCurrentActivityActor(activity, actor) &&
                            actor.committedSnapshot == committed
                    }
                    dashboard.onActivity { PhysicalFixturePaths.assertDashboardActivityOwner(it, owner,
                        NavigationTarget(NavigationTargetKind.SERVER_HOME, savedDashboardScope), Scope()) }
                    val selectedNavigation = navigation.capture()
                    assertEquals("Normal lead selection persists the exact fixture server hint", Scope(),
                        selectedNavigation.scopes[owner.serverId])
                    assertTrue("The UI selection advances the saved navigation revision", selectedNavigation.revision > originalNavigation.revision)
                    latestOwnedNavigationRevision = selectedNavigation.revision
                }
            } finally {
                val latest = navigation.capture()
                val ownedRevision = latestOwnedNavigationRevision
                if (ownedRevision != null && latest.revision == ownedRevision) {
                    when (val restore = navigation.rememberScope(ownedRevision, owner.serverId, savedDashboardScope)) {
                        is com.lateapex.collie.data.NavigationMutationResult.Committed -> assertEquals(
                            "Revision-CAS restores the exact captured dashboard scope hint", savedDashboardScope,
                            navigation.capture().scopes[owner.serverId])
                        is com.lateapex.collie.data.NavigationMutationResult.Conflict -> assertEquals(
                            "Concurrent navigation state is preserved", restore.current, navigation.capture())
                    }
                } else if (latest.revision != originalNavigation.revision) {
                    assertTrue("A newer operator navigation revision is preserved", latest.revision >
                        (ownedRevision ?: originalNavigation.revision))
                }
            }
            samePair()
        }
    }

    /** Native New exposes host-owned Recent and Favourites rows; only a fixture path is starred, then restored. */
    @Test
    fun nativeFolderPickerSelectsRecentAndRestoresFixtureFavouriteState() {
        val live = live()
        val actor = requireNotNull(live.repository.readContext(live.scope, live.paneId))
        val foldersResult = runBlocking { live.repository.folders(live.scope, actor) }
        assertTrue("The live host folder list must be available", foldersResult is ApiResult.Success)
        val beforeFolders = (foldersResult as ApiResult.Success).value
        assertTrue("The fixture root must already be in the host's recent or favourite list",
            live.root in beforeFolders.recent || live.root in beforeFolders.favourites)
        assertTrue("Folder-list actor must remain current", live.repository.isCurrent(actor))
        val launchersResult = runBlocking { live.repository.launchers(live.scope, actor) }
        assertTrue("The live host starter catalog must be available", launchersResult is ApiResult.Success)
        val candidates = NewLaunchModel.choices((launchersResult as ApiResult.Success).value)
            .filter { it.available && it.target.shell == true && it.cwd.isNullOrBlank() }
        assertTrue("Stock host must provide an unpinned shell target for the native folder picker", candidates.isNotEmpty())
        assertTrue("Starter catalog actor must remain current", live.repository.isCurrent(actor))
        val candidate = candidates.first()
        val originalFavorite = live.root in beforeFolders.favourites

        try {
            ActivityScenario.launch<NewActivity>(PhysicalFixturePaths.ownedIntent(
                NewActivity.intent(live.app, live.scope), live.owner, NavigationTarget(NavigationTargetKind.NEW_LAUNCH, live.scope))).use { scenario ->
                scenario.onActivity { PhysicalFixturePaths.assertActivityOwner(it, live.owner,
                    NavigationTarget(NavigationTargetKind.NEW_LAUNCH, live.scope), null) }
            await(scenario, "native New screen loads its actual folder choices") { activity ->
                radioChoices(activity).any { it.text.toString() == candidate.label } &&
                    activity.findViewById<View>(android.R.id.content).isShown
            }
            scenario.onActivity {
                val accepted = requireNotNull(PhysicalFixturePaths.existingAcceptedActor(it, "contextKey"))
                PhysicalFixturePaths.assertActivityOwner(it, live.owner,
                    NavigationTarget(NavigationTargetKind.NEW_LAUNCH, live.scope), accepted)
            }
            scenario.onActivity { activity ->
                val target = radioChoices(activity).single { it.text.toString() == candidate.label }
                assertTrue("Folder picker target must be an actual available native radio choice", target.isEnabled)
                assertTrue("Selecting the shell target must reveal the real native folder picker", target.performClick())
            }
            await(scenario, "fixture folder appears in native Recent or Favourites") { activity ->
                starButton(activity, live.root) != null
            }
            scenario.onActivity { activity ->
                val star = requireNotNull(starButton(activity, live.root))
                assertEquals("Fixture row must appear under the actual upstream section",
                    if (originalFavorite) activity.getString(R.string.folder_favourites) else activity.getString(R.string.folder_recent),
                    folderSection(star)?.text?.toString())
            }

            val firstAction = if (originalFavorite) R.string.folder_unstar_accessibility else R.string.folder_star_accessibility
            scenario.onActivity { activity ->
                val button = requireNotNull(starButton(activity, live.root, activity.getString(firstAction, live.root)))
                assertTrue("Native favourite action must be enabled for the host-owned fixture path", button.isEnabled)
                assertTrue("Favourite state must change through the actual native row button", button.performClick())
            }
            val nextAction = if (originalFavorite) R.string.folder_star_accessibility else R.string.folder_unstar_accessibility
            await(scenario, "native favourite change is reflected by the same fixture path") { activity ->
                starButton(activity, live.root, activity.getString(nextAction, live.root))?.isEnabled == true
            }
            if (originalFavorite) {
                scenario.onActivity { activity ->
                    val button = requireNotNull(starButton(activity, live.root, activity.getString(R.string.folder_star_accessibility, live.root)))
                    assertEquals("Removing a favourite returns that row to actual Recent", activity.getString(R.string.folder_recent), folderSection(button)?.text?.toString())
                    assertTrue(button.performClick())
                }
            } else {
                scenario.onActivity { activity ->
                    val button = requireNotNull(starButton(activity, live.root, activity.getString(R.string.folder_unstar_accessibility, live.root)))
                    assertTrue(button.performClick())
                }
            }
            await(scenario, "favourite state is restored through the native folder picker") { activity ->
                (starButton(activity, live.root, activity.getString(if (originalFavorite) R.string.folder_unstar_accessibility else R.string.folder_star_accessibility, live.root))?.isEnabled == true)
            }
            scenario.onActivity { activity ->
                val button = requireNotNull(starButton(activity, live.root))
                assertEquals("Native folder UI must restore the original favourite state",
                    if (originalFavorite) activity.getString(R.string.folder_favourites) else activity.getString(R.string.folder_recent),
                    folderSection(button)?.text?.toString())
                val row = descendants(activity.findViewById(android.R.id.content)).single {
                    it.isShown && it.contentDescription?.toString() == activity.getString(R.string.folder_select_accessibility, live.root)
                }
                assertTrue("Fixture path must be selected through its actual native Recent/Favourites row", row.isEnabled && row.performClick())
                val folderInput = descendants(activity.findViewById(android.R.id.content)).filterIsInstance<EditText>().single {
                    it.contentDescription?.toString() == activity.getString(R.string.new_folder_manual_accessibility)
                }
                assertEquals("Selecting the host-owned folder row must set the exact fixture path", live.root, folderInput.text.toString())
            }
            }
        } catch (failure: Throwable) {
            val currentActor = live.repository.readContext(live.scope, null)
            val currentFolders = currentActor?.let { actor ->
                runBlocking { live.repository.folders(live.scope, actor) }
                    .let { result -> (result as? ApiResult.Success)?.value }
            }
            Log.e(TAG, "stockFolderPickerFailure=${failure::class.java.simpleName} fixtureRoot=${live.root} " +
                "expectedFavorite=$originalFavorite actualFavorite=${currentFolders?.let { live.root in it.favourites }} " +
                "actualRecent=${currentFolders?.let { live.root in it.recent }}")
            throw failure
        }
        val restoredActor = requireNotNull(live.repository.readContext(live.scope, null)) { "Native New page must retain a current scoped read actor" }
        assertTrue("Native folder interaction must retain its current actor", live.repository.isCurrent(restoredActor))
        assertTrue("Native folder interaction must preserve the exact installed connection", PhysicalFixturePaths.connectionStore(live.app).connection.value === live.connection)
        val restoredFolders = runBlocking { live.repository.folders(live.scope, restoredActor) }
        assertTrue("After native favourite restore the host folder list remains readable", restoredFolders is ApiResult.Success)
        val finalFolders = (restoredFolders as ApiResult.Success).value
        assertEquals("Favorite acceptance must restore the fixture path's original favourite state", originalFavorite,
            live.root in finalFolders.favourites)
        assertTrue("Removing a test favourite must leave the fixture in Recent", originalFavorite || live.root in finalFolders.recent)
        assertTrue("Native folder acceptance must preserve the original pairing", PhysicalFixturePaths.connectionStore(live.app).connection.value === live.connection)
    }

    private fun focusThroughNativePaneActions(activity: PaneActivity) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val menu = activity.findViewById<View>(R.id.refresh_button)
            assertTrue("Pane actions menu must be available on the selected fixture pane", menu.isShown && menu.isEnabled)
            assertTrue("Show in terminal must be reached from the actual Pane actions menu", menu.performClick())
        }
        onView(withText(R.string.pane_action_focus)).inRoot(isDialog()).perform(click())
    }

    private fun renameActiveTabThroughNativeUi(activity: PaneActivity, tab: TabSummary, label: String) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            ensureTabStripVisible(activity)
            val chip = activeTabChip(activity, tab)
            assertTrue("Created tab actions must open through its actual active tab chip", chip.performClick())
        }
        onView(withText(R.string.tab_action_rename)).inRoot(isDialog()).perform(click())
        onView(isAssignableFrom(EditText::class.java)).inRoot(isDialog()).perform(replaceText(label))
        onView(withText(R.string.tab_action_rename)).inRoot(isDialog()).perform(click())
    }

    private fun closeActiveTabThroughNativeUi(activity: PaneActivity, label: String) {
        val tab = requireNotNull(currentSnapshotFor(activity).tabs.singleOrNull { it.label == label })
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            ensureTabStripVisible(activity)
            assertTrue("Close must open actions for only the uniquely named test tab", activeTabChip(activity, tab).performClick())
        }
        onView(withText(R.string.tab_action_close)).inRoot(isDialog()).perform(click())
        val armed = activity.resources.getQuantityString(R.plurals.tab_close_again, 1, 1)
        onView(withText(armed)).inRoot(isDialog()).perform(click())
    }

    private fun currentSnapshotFor(activity: PaneActivity): SnapshotResponse {
        val app = activity.application as CollieApplication
        val scope = Scope(
            activity.intent.getStringExtra(PaneActivity.EXTRA_HOST)?.takeIf(String::isNotBlank),
            activity.intent.getStringExtra(PaneActivity.EXTRA_SESSION)?.takeIf(String::isNotBlank),
        )
        val paneId = requireNotNull(activity.intent.getStringExtra(PaneActivity.EXTRA_PANE_ID))
        val actor = requireNotNull(PhysicalFixturePaths.repository(app).readContext(scope, paneId))
        val result = runBlocking { PhysicalFixturePaths.repository(app).snapshot(scope, actor) }
        assertTrue("Current live tab inventory must be readable", result is ApiResult.Success)
        assertTrue("Current pane actor must remain admitted for tab actions", PhysicalFixturePaths.repository(app).isCurrent(actor))
        return (result as ApiResult.Success).value
    }

    private fun ensureTabStripVisible(activity: PaneActivity) {
        val reveal = activity.findViewById<View>(R.id.show_tabs_button)
        if (reveal?.isShown == true) assertTrue("Tab strip must open through its native Show tabs control", reveal.performClick())
    }

    private fun activeTabChip(activity: PaneActivity, tab: TabSummary): View {
        val label = tab.label.ifBlank { tab.number.toString() }
        val description = activity.getString(R.string.pane_tab_current_description, label)
        return descendants(activity.findViewById(R.id.tab_items)).single {
            it.isShown && it.contentDescription?.toString() == description
        }
    }

    private fun awaitCurrentTabChip(live: Live, activity: PaneActivity, paneId: String) {
        val deadline = SystemClock.uptimeMillis() + WAIT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            val actor = live.repository.readContext(live.scope, paneId)
            val snapshot = actor?.let { snapshotResult(live, it) }
            val pane = snapshot?.panes()?.singleOrNull { it.paneId == paneId }
            val tab = pane?.let { current -> snapshot?.tabs?.singleOrNull { it.tabId == current.tabId } }
            var visible = false
            if (tab != null && actor != null && live.repository.isCurrent(actor)) {
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val description = activity.getString(R.string.pane_tab_current_description, tab.label.ifBlank { tab.number.toString() })
                    visible = descendants(activity.findViewById(R.id.tab_items)).any {
                        it.isShown && it.contentDescription?.toString() == description
                    }
                }
                if (visible) return
            }
            SystemClock.sleep(250)
        }
        throw AssertionError("Stock organization UI timed out: created tab chip is loaded and current")
    }

    private fun snapshotResult(live: Live, actor: ScopedReadContext): SnapshotResponse? =
        (runBlocking { live.repository.snapshot(live.scope, actor) } as? ApiResult.Success)?.value

    private fun uiPathMatches(root: String, visible: String?): Boolean {
        val value = visible?.trim()?.trimEnd('/') ?: return false
        return value == root || value == "~" + root.removePrefix(PhysicalFixturePaths.home)
    }

    private fun starButton(activity: NewActivity, path: String, description: String? = null): View? {
        val accepted = if (description != null) setOf(description) else setOf(
            activity.getString(R.string.folder_star_accessibility, path),
            activity.getString(R.string.folder_unstar_accessibility, path),
        )
        return descendants(activity.findViewById(android.R.id.content)).singleOrNull {
            it.isShown && it.contentDescription?.toString() in accepted
        }
    }

    private fun folderSection(button: View): TextView? {
        val row = button.parent as? ViewGroup ?: return null
        val picker = row.parent as? ViewGroup ?: return null
        val rowIndex = picker.indexOfChild(row)
        for (index in rowIndex - 1 downTo 0) {
            (picker.getChildAt(index) as? TextView)?.let { return it }
        }
        return null
    }

    private fun radioChoices(activity: NewActivity): List<RadioButton> = descendants(activity.findViewById(android.R.id.content))
        .filterIsInstance<RadioButton>().filter { it.isShown }

    private fun dashboardIntent(app: CollieApplication, owner: PhysicalFixturePaths.Owner, scope: Scope) =
        PhysicalFixturePaths.ownedIntent(Intent(app, DashboardActivity::class.java), owner,
            NavigationTarget(NavigationTargetKind.SERVER_HOME, scope))

    private fun paneIntent(live: Live, paneId: String, title: String?, cwd: String?, agent: String = "shell") = PhysicalFixturePaths.ownedIntent(Intent(live.app, PaneActivity::class.java)
        .putExtra(PaneActivity.EXTRA_PANE_ID, paneId)
        .putExtra(PaneActivity.EXTRA_AGENT, agent)
        .putExtra(PaneActivity.EXTRA_HOST, live.scope.host)
        .putExtra(PaneActivity.EXTRA_SESSION, live.scope.session)
        .putExtra(PaneActivity.EXTRA_TITLE, title ?: "Disposable stock organization fixture")
        .putExtra(PaneActivity.EXTRA_CWD, cwd), live.owner,
        NavigationTarget(NavigationTargetKind.PANE, live.scope, subjectId = paneId))

    private fun awaitSnapshot(live: Live, subject: String, checkpoint: String, ready: (SnapshotResponse) -> Boolean): SnapshotResponse {
        val deadline = SystemClock.uptimeMillis() + WAIT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            val actor = live.repository.readContext(live.scope, subject)
            if (actor != null) {
                val result = runBlocking { live.repository.snapshot(live.scope, actor) }
                if (result is ApiResult.Success && live.repository.isCurrent(actor) && ready(result.value)) return result.value
            }
            SystemClock.sleep(500)
        }
        throw AssertionError("Stock organization acceptance timed out: $checkpoint")
    }

    private fun awaitSnapshotOrNull(live: Live, subject: String): SnapshotResponse? {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val actor = live.repository.readContext(live.scope, subject)
            if (actor != null) {
                val result = runBlocking { live.repository.snapshot(live.scope, actor) }
                if (result is ApiResult.Success && live.repository.isCurrent(actor)) return result.value
            }
            SystemClock.sleep(500)
        }
        return null
    }

    private fun snapshot(live: Live, actor: ScopedReadContext): SnapshotResponse {
        val result = runBlocking { live.repository.snapshot(live.scope, actor) }
        assertTrue("Real host snapshot must succeed under the exact read actor", result is ApiResult.Success)
        assertTrue("Original read actor must remain current", live.repository.isCurrent(actor))
        return (result as ApiResult.Success).value
    }

    private fun exactPane(snapshot: SnapshotResponse, scope: Scope, paneId: String): PaneSummary =
        requireNotNull(snapshot.panes().singleOrNull { it.paneId == paneId && it.host == scope.host && it.session == scope.session }) {
            "Live snapshot must contain the exact scoped fixture pane"
        }

    private fun SnapshotResponse.panes() = agents + shellPanes

    private fun awaitResumedPane(checkpoint: String, ready: (PaneActivity) -> Boolean): PaneActivity {
        val deadline = SystemClock.uptimeMillis() + WAIT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            var found: PaneActivity? = null
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<PaneActivity>().singleOrNull()
                if (activity != null) {
                    val actor = PhysicalFixturePaths.existingViewModel(activity, PaneViewModel::class.java).state.value.paneReadContext
                    if (actor != null && PhysicalFixturePaths.isCurrentActivityActor(activity, actor) && ready(activity)) {
                        val app = activity.application as CollieApplication
                        val target = requireNotNull(PhysicalFixturePaths.existingActivityDestination(activity).target)
                        PhysicalFixturePaths.assertPaneActivityOwner(activity, PhysicalFixturePaths.lane(app).owner, target)
                        found = activity
                    }
                }
            }
            found?.let { return it }
            SystemClock.sleep(100)
        }
        throw AssertionError("Stock organization UI timed out: $checkpoint")
    }

    private fun <T : Activity> await(scenario: ActivityScenario<T>, checkpoint: String, ready: (T) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + WAIT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            var matched = false
            scenario.onActivity { matched = ready(it) }
            if (matched) return
            SystemClock.sleep(100)
        }
        throw AssertionError("Stock organization UI timed out: $checkpoint")
    }

    private fun descendants(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) addAll(descendants(root.getChildAt(index)))
    }

    companion object {
        private const val TAG = "CollieOrganizationAcceptance"
        private const val WAIT_MS = 45_000L
        private const val REQUIRED_ORIGIN = "https://prod.lateapexllc.com/completion/"
        private const val REQUIRED_CREW_ORIGIN = "https://prod.lateapexllc.com/completion-crew/"
    }
}
