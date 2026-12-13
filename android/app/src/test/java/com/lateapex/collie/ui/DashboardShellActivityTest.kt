package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.R
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.FrozenLaunchIntent
import com.lateapex.collie.data.LaunchIntentState
import com.lateapex.collie.data.StoredLaunchIntent
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.AgentStatus
import com.lateapex.collie.network.CreateResponse
import com.lateapex.collie.network.PaneSummary
import com.lateapex.collie.network.WorkspaceSummary
import com.lateapex.collie.network.WorktreeOpenResponse
import org.junit.Assert.assertEquals
import com.lateapex.collie.network.ApiResult
import android.view.ViewGroup
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
class DashboardShellActivityTest {
    @Test
    fun keyboardInputKeepsDashboardOpenAndBackExitsAtTheRootScope() {
        val controller = Robolectric.buildActivity(DashboardActivity::class.java).create().start().resume()
        val activity = controller.get()
        try {
            for (action in listOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) {
                activity.dispatchKeyEvent(android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_TAB))
            }
            assertFalse(activity.isFinishing)
            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(activity.isFinishing)
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    fun dashboardTouchDownExtendsTheActiveIdleDeadline() {
        val controller = Robolectric.buildActivity(DashboardActivity::class.java).create().start().resume()
        val activity = controller.get()
        try {
            DashboardActivity::class.java.getDeclaredMethod("render", MainUiState::class.java).apply {
                isAccessible = true
                invoke(activity, MainUiState(configured = true))
            }
            val deadline = DashboardActivity::class.java.getDeclaredField("idleDeadline").apply { isAccessible = true }
            deadline.setLong(activity, 1L)
            val now = android.os.SystemClock.uptimeMillis()
            val event = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, 24f, 24f, 0)
            try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
            assertTrue("ACTION_DOWN routed through the Activity extends the idle deadline", deadline.getLong(activity) > 1L)
            assertTrue("the renewed deadline is based on current wall time", deadline.getLong(activity) >= System.currentTimeMillis())
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    fun pairingCancellationResultClearsPendingNavigationAndReturnsToImporter() {
        val controller = Robolectric.buildActivity(DashboardActivity::class.java).create()
        val activity = controller.get()
        val pendingRevision = DashboardActivity::class.java.getDeclaredField("pendingPairingNavigationRevision")
            .apply { isAccessible = true }
        val pendingEpoch = DashboardActivity::class.java.getDeclaredField("pendingPairingLaunchEpoch")
            .apply { isAccessible = true }
        val launchEpoch = DashboardActivity::class.java.getDeclaredField("pairingLaunchEpoch")
            .apply { isAccessible = true }
        val importParent = DashboardActivity::class.java.getDeclaredField("importPairingParent")
            .apply { isAccessible = true }
        pendingRevision.set(activity, 4L)
        pendingEpoch.set(activity, 2L)
        launchEpoch.setLong(activity, 2L)
        importParent.setBoolean(activity, true)

        DashboardActivity::class.java.getDeclaredMethod(
            "onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, android.content.Intent::class.java,
        ).apply { isAccessible = true }.invoke(activity, 29029, android.app.Activity.RESULT_CANCELED, null)

        assertEquals("cancel clears the original navigation revision", null, pendingRevision.get(activity))
        assertEquals("cancel clears the captured launch epoch", null, pendingEpoch.get(activity))
        assertFalse("cancel clears importer ownership after returning", importParent.getBoolean(activity))
        assertTrue("a canceled pairing flow returns to its import parent", activity.isFinishing)
        controller.destroy()
    }

    @org.robolectric.annotation.Implements(android.app.Activity::class)
    class ReloadShadow : org.robolectric.shadows.ShadowActivity() {
        var requests = 0
        @org.robolectric.annotation.Implementation
        override fun recreate() { requests++ }
    }

    @Test
    @org.robolectric.annotation.Config(shadows = [ReloadShadow::class])
    fun signInBannerReloadRequestsExactlyOneActivityRecreation() {
        val controller = Robolectric.buildActivity(DashboardActivity::class.java).create()
        val activity = controller.get()
        try {
            DashboardActivity::class.java.getDeclaredMethod("render", MainUiState::class.java).apply {
                isAccessible = true
                invoke(activity, MainUiState(configured = true, authError = true))
            }
            val reload = activity.findViewById<View>(R.id.dashboard_connection_reload)
            assertEquals(View.VISIBLE, reload.visibility)
            val shadow = org.robolectric.shadow.api.Shadow.extract<ReloadShadow>(activity)
            assertEquals(0, shadow.requests)
            assertTrue(reload.performClick())
            assertEquals(1, shadow.requests)
        } finally { controller.destroy() }
    }

    private lateinit var legacyActivityFixture: LegacyActivityFixture
    @org.junit.Before fun installLegacyActivityDestinationFixture() {
        legacyActivityFixture = LegacyActivityFixture(androidx.test.core.app.ApplicationProvider.getApplicationContext<com.lateapex.collie.CollieApplication>())
    }
    @org.junit.After fun releaseLegacyActivityDestinationFixture() { legacyActivityFixture.close() }

    @Test
    fun dashboardDefaultFactoryCreatesTheApplicationOnlyViewModelConstructor() {
        val activity = Robolectric.buildActivity(
            DashboardActivity::class.java,
            Intent(ApplicationProvider.getApplicationContext(), DashboardActivity::class.java),
        ).create().get()

        assertNotNull(ViewModelProvider(activity)[MainViewModel::class.java])
    }

    @Test
    fun scopeRowsExposeCurrentSelectionToAccessibility() {
        val activity = Robolectric.buildActivity(
            DashboardActivity::class.java,
            Intent(ApplicationProvider.getApplicationContext(), DashboardActivity::class.java),
        ).create().get()
        val scopeRow = DashboardActivity::class.java.declaredMethods.single { it.name == "scopeRow" }.apply {
            isAccessible = true
        }
        var selected = 0
        fun row(active: Boolean) = scopeRow.invoke(
            activity,
            "Workshop",
            "Host",
            active,
            true,
            false,
            R.color.collie_muted,
            { selected += 1 },
        ) as View

        val current = row(true)
        val other = row(false)
        assertTrue(current.isSelected)
        assertEquals(activity.getString(R.string.dashboard_scope_current), ViewCompat.getStateDescription(current))
        assertFalse(other.isSelected)
        assertTrue(other.performClick())
        assertEquals(1, selected)
        assertEquals(null, ViewCompat.getStateDescription(other))
    }

    @Test
    fun connectionBannerActionsKeepTheFortyEightDpTouchFloor() {
        val activity = Robolectric.buildActivity(
            DashboardActivity::class.java,
            Intent(ApplicationProvider.getApplicationContext(), DashboardActivity::class.java),
        ).create().get()
        val floor = activity.resources.getDimensionPixelSize(R.dimen.collie_touch_target)

        listOf(
            R.id.dashboard_connection_retry,
            R.id.dashboard_connection_reload,
            R.id.dashboard_idle_resume,
            R.id.dashboard_organize_button,
            R.id.host_switcher,
            R.id.session_switcher,
        ).forEach { id ->
            val control = activity.findViewById<View>(id)
            assertTrue("view $id should retain a 48dp height", control.layoutParams.height >= floor ||
                (control.layoutParams.height == android.view.ViewGroup.LayoutParams.WRAP_CONTENT && control.minimumHeight >= floor))
        }
        assertTrue(activity.findViewById<View>(R.id.dashboard_connection_reload).layoutParams.width >= floor)
        assertTrue(activity.findViewById<View>(R.id.dashboard_connection_banner).layoutParams.height >= floor)
        assertEquals(activity.getString(R.string.organization_open_accessibility),
            activity.findViewById<View>(R.id.dashboard_organize_button).contentDescription)
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "w600dp-h900dp")
    fun narrowLargeTextMovesNewAndSettingsIntoReachableSecondHeaderRow() {
        val activity = Robolectric.buildActivity(
            DashboardActivity::class.java,
            Intent(ApplicationProvider.getApplicationContext(), DashboardActivity::class.java),
        ).create().get()
        val newButton = activity.findViewById<View>(R.id.new_workflow_button)
        val settingsButton = activity.findViewById<View>(R.id.settings_button)
        val header = activity.findViewById<ViewGroup>(R.id.dashboard_header_row)
        val actions = activity.findViewById<ViewGroup>(R.id.dashboard_header_overflow_actions)

        assertSame(header, newButton.parent)
        assertSame(header, settingsButton.parent)
        activity.configureResponsiveDashboardHeader(widthDp = 411, fontScale = 1f)
        assertSame(actions, newButton.parent)
        assertSame(actions, settingsButton.parent)
        activity.configureResponsiveDashboardHeader(widthDp = 320, fontScale = 2f)

        assertEquals(View.VISIBLE, actions.visibility)
        assertSame(actions, activity.findViewById<View>(R.id.dashboard_changes_button).parent)
        val servers = activity.findViewById<View>(R.id.dashboard_servers_button)
        assertSame(header, servers.parent)
        val host = activity.findViewById<View>(R.id.host_switcher)
        val session = activity.findViewById<View>(R.id.session_switcher)
        val selectors = host.parent as ViewGroup
        assertSame(selectors, session.parent)
        assertSame(header.parent, selectors.parent)
        host.visibility = View.VISIBLE
        session.visibility = View.VISIBLE
        val width = (320 * activity.resources.displayMetrics.density).toInt()
        selectors.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        selectors.layout(0, 0, width, selectors.measuredHeight)
        assertTrue(host.width > 0 && host.left >= 0 && host.right <= width)
        assertTrue(session.width > 0 && session.left >= 0 && session.right <= width)
        assertSame(actions, newButton.parent)
        assertSame(actions, settingsButton.parent)
        assertTrue(newButton.layoutParams.height >= activity.resources.getDimensionPixelSize(R.dimen.collie_touch_target))
        assertTrue(settingsButton.layoutParams.width >= activity.resources.getDimensionPixelSize(R.dimen.collie_touch_target))
        assertTrue(settingsButton.layoutParams.height >= activity.resources.getDimensionPixelSize(R.dimen.collie_touch_target))
        assertEquals(activity.getString(R.string.new_title), (newButton as android.widget.TextView).text)
        assertTrue("The Settings icon remains an accessible named control", settingsButton.contentDescription?.isNotBlank() == true)
    }

    @Test
    fun idlePauseCoversWithoutDestroyingDashboardAndCatchUpRemovesTheButton() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val catchUp = kotlinx.coroutines.CompletableDeferred<ApiResult<com.lateapex.collie.network.SnapshotResponse>>()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val snapshot = com.lateapex.collie.network.SnapshotResponse(
            bridge = "connected", agents = emptyList(), shellPanes = emptyList(),
            workspaces = emptyList(), tabs = emptyList(), ts = 1,
        )
        val store = object : com.lateapex.collie.data.ConnectionStore {
            override val connection = kotlinx.coroutines.flow.MutableStateFlow<Connection?>(
                Connection(CollieOrigin("https://catch-up.fixture/"), "read-only fixture", "paired-read-only-fixture-token"))
            override fun save(connection: Connection) { error("Catch-up fixture cannot install credentials") }
            override fun clear() { error("Catch-up fixture cannot retire credentials") }
        }
        val api = object : com.lateapex.collie.network.CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope): ApiResult<com.lateapex.collie.network.BridgeConfigResponse> =
                ApiResult.Failure(com.lateapex.collie.network.ApiFailure.Network("Controlled catch-up config unavailable"))
            override suspend fun refresh(connection: Connection, scope: Scope): ApiResult<com.lateapex.collie.network.ActionResponse> =
                ApiResult.Success(com.lateapex.collie.network.ActionResponse(true), 200)
            override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<com.lateapex.collie.network.SnapshotResponse> =
                if (reads.incrementAndGet() == 1) ApiResult.Success(snapshot, 200) else catchUp.await()
        }
        val owner = legacyActivityFixture.installRepository(
            com.lateapex.collie.data.CollieRepository(api, store, app.container.originValidator),
        )
        val intent = Intent(app, DashboardActivity::class.java)
        owner.envelope(NavigationTarget(NavigationTargetKind.SERVER_HOME, Scope())).putOn(intent)
        val controller = Robolectric.buildActivity(DashboardActivity::class.java, intent).create().start().resume()
        try {
            val activity = controller.get()
            val destination = ActivityServerDestination.retain(activity, app.container)
            assertEquals(owner.serverId, destination.serverId)
            assertEquals(owner.credentialIncarnation, destination.credentialIncarnation)
            shadowOf(activity.mainLooper).idle()
            assertEquals(1, reads.get())
            val dashboard = activity.findViewById<View>(R.id.dashboard_panel)
            DashboardActivity::class.java.getDeclaredMethod("enterIdlePause").apply {
                isAccessible = true
                DashboardActivity::class.java.getDeclaredField("idleDeadline").apply {
                    isAccessible = true
                    setLong(activity, 0L)
                }
                invoke(activity)
            }

            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.dashboard_idle_cover).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.dashboard_idle_resume).visibility)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                activity.findViewById<View>(R.id.dashboard_panel).importantForAccessibility)

            activity.findViewById<View>(R.id.dashboard_idle_resume).performClick()
            shadowOf(activity.mainLooper).idle()

            assertEquals(2, reads.get())
            assertFalse(catchUp.isCompleted)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.dashboard_idle_resume).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.dashboard_idle_progress).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.dashboard_idle_cover).visibility)
            org.junit.Assert.assertSame(dashboard, activity.findViewById<View>(R.id.dashboard_panel))

            // The real request, rather than a fabricated render/clock advance, finishes catch-up.
            assertTrue(catchUp.complete(ApiResult.Success(snapshot.copy(ts = 2), 200)))
            val completedDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (activity.findViewById<View>(R.id.dashboard_idle_cover).visibility != View.GONE &&
                System.nanoTime() < completedDeadline) {
                shadowOf(activity.mainLooper).idle()
                Thread.sleep(5)
            }
            assertEquals(View.GONE, activity.findViewById<View>(R.id.dashboard_idle_cover).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.dashboard_idle_progress).visibility)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, dashboard.importantForAccessibility)
            org.junit.Assert.assertSame(dashboard, activity.findViewById<View>(R.id.dashboard_panel))
        } finally { catchUp.cancel(); controller.pause().stop().destroy() }
    }

    @Test
    fun configuredReadOnlyConnectionShowsTheCanonicalPairingRemedyStrip() {
        val activity = Robolectric.buildActivity(
            DashboardActivity::class.java,
            Intent(ApplicationProvider.getApplicationContext(), DashboardActivity::class.java),
        ).create().get()

        DashboardActivity::class.java.getDeclaredMethod("render", MainUiState::class.java).apply {
            isAccessible = true
            invoke(activity, MainUiState(configured = true, paired = false, writeAuthorized = false))
        }

        val banner = activity.findViewById<android.widget.TextView>(R.id.dashboard_read_only_banner)
        assertEquals(View.VISIBLE, banner.visibility)
        assertEquals(activity.getString(R.string.read_only_not_paired), banner.text.toString())
        assertTrue(banner.isClickable)
        assertTrue(banner.performClick())
        assertEquals(SettingsActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
    }

    @Test
    fun sectionToggleIsAChevronThatDoesNotRotate() {
        val toggle = boundSectionToggle(open = false)
        assertEquals(View.VISIBLE, toggle.visibility)
        assertEquals(0f, toggle.rotation, 0f)
        assertEquals(R.drawable.ic_history_chevron_right, shadowOf(toggle.drawable).createdFromResId)
    }

    @Test
    fun openSectionToggleIsADownChevron() {
        val toggle = boundSectionToggle(open = true)
        assertEquals(0f, toggle.rotation, 0f)
        assertEquals(R.drawable.ic_history_chevron_down, shadowOf(toggle.drawable).createdFromResId)
    }

    private fun boundSectionToggle(open: Boolean): ImageView {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val parent = FrameLayout(ContextThemeWrapper(context, R.style.Theme_Collie))
        val adapter = DashboardAdapter(onPane = {}, onSpace = {})
        adapter.submitList(
            listOf(
                DashboardItem.PaneSection(
                    bucket = TriageBucket.RECENT,
                    panes = listOf(
                        PaneRow(pane = pane("recent", AgentStatus.IDLE, seen = 1_000), title = "recent", metadata = "", age = null),
                    ),
                    open = open,
                ),
            ),
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val holder = adapter.onCreateViewHolder(parent, adapter.getItemViewType(0))
        adapter.onBindViewHolder(holder, 0)
        return holder.itemView.findViewById(R.id.section_toggle)
    }

    private fun pane(id: String, status: AgentStatus, seen: Long?) = PaneSummary(
        paneId = id,
        workspaceId = "w1",
        workspaceLabel = "project",
        workspaceNumber = 1,
        tabId = "w1:t1",
        agent = "codex",
        status = status,
        cwd = "/repo/project",
        focused = false,
        lastSeenAt = seen,
    )

    @Test
    fun worktreeFlowIsOneSheet() {
        val activity = launchDashboardWithWorktreeRepos(listOf(repo("collie-app")))
        activity.startWorktreeFlowForTest()
        val sheet = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
        assertNotNull(sheet.findViewById<EditText>(R.id.worktree_branch_input))
        assertEquals(
            "In /repos/collie-app\nBranches from the repository's current HEAD.",
            sheet.findViewById<TextView>(R.id.worktree_base_caption)!!.text.toString(),
        )
        assertEquals(1, ShadowDialog.getShownDialogs().size)
    }

    @Test
    fun anUnopenedWorktreeCanStillBeOpenedAndWaitsForConfirmation() {
        val app = ApplicationProvider.getApplicationContext<com.lateapex.collie.CollieApplication>()
        val store = object : com.lateapex.collie.data.ConnectionStore {
            override val connection = kotlinx.coroutines.flow.MutableStateFlow<com.lateapex.collie.domain.Connection?>(
                com.lateapex.collie.domain.Connection(com.lateapex.collie.domain.CollieOrigin("https://worktree.fixture/"), "phone", null))
            override fun save(connection: com.lateapex.collie.domain.Connection) { this.connection.value = connection }
            override fun clear() { connection.value = null }
        }
        unknownPresentationRepository(app)
        run {
            // Restored after the one-sheet rework dropped it: the old options sheet listed every
            // linked worktree with no open space, and opening one asked first (NativeInteractionTest
            // openWorktreeWaitsForConfirmation, removed 2026-09-10).
            val activity = launchDashboardWithWorktreeRepos(listOf(repo("collie-app")))
            val opened = mutableListOf<String>()
            activity.worktreeLister = { _, _ ->
                ApiResult.Success(
                    com.lateapex.collie.network.WorktreeListResponse(
                        ok = true,
                        worktrees = listOf(
                            com.lateapex.collie.network.Worktree("/repos/collie-app", "main", "collie-app", linked = false, prunable = false),
                            com.lateapex.collie.network.Worktree("/fixture/existing", "existing-fixture", null, linked = true, prunable = false),
                            com.lateapex.collie.network.Worktree("/fixture/open", "already-open", "w9", linked = true, prunable = false),
                        ),
                    ),
                    200,
                )
            }
            activity.worktreeOpener = { _, path, _ -> opened += path; ApiResult.Failure(com.lateapex.collie.network.ApiFailure.Network("fixture")) }
            activity.startWorktreeFlowForTest()
            val sheet = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val existing = sheet.findViewById<ViewGroup>(R.id.worktree_existing)!!
            val labels = (0 until existing.childCount).map(existing::getChildAt).filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(labels.contains("existing-fixture"))
            assertFalse(labels.contains("already-open"))
            assertFalse(labels.contains("main"))

            (0 until existing.childCount).map(existing::getChildAt).filterIsInstance<TextView>().single { it.text == "existing-fixture" }.performClick()
            val confirm = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            assertEquals(activity.getString(R.string.worktree_open_title), confirm.findViewById<TextView>(R.id.collie_sheet_title)!!.text.toString())
            assertTrue(opened.isEmpty())
        }
    }

    @Test
    fun http200OutcomeUnknownOpensReachableRetryAndDuplicateRiskAbandonActions() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val owner = unknownPresentationRepository(app)
        val controller = Robolectric.buildActivity(DashboardActivity::class.java, Intent(app, DashboardActivity::class.java))
        controller.create()
        val repository = LegacyFixtureDependencies.activityBoundRepository(app.container, owner, controller.get())
        val activity = controller.start().resume().get()
        try {
            val viewModel = DashboardActivity::class.java.getDeclaredField("viewModel").apply { isAccessible = true }.get(activity) as MainViewModel
            val scope = viewModel.currentScope
            val context = repository.readContext(scope)!!
            val record = StoredLaunchIntent(
                FrozenLaunchIntent(
                    requestId = "33333333-3333-4333-8333-333333333333",
                    origin = context.key.origin,
                    mount = context.key.origin,
                    connectionGeneration = context.key.connectionGeneration,
                    pairedDeviceIdentity = context.key.pairedDeviceIdentity,
                    leadEpoch = context.key.leadEpoch,
                    host = context.key.host,
                    session = context.key.session,
                    subjectIdentity = context.key.subjectIdentity,
                    operation = "launch",
                    confirmedNoPrompts = false,
                    canonicalBody = "{\"requestId\":\"33333333-3333-4333-8333-333333333333\",\"shell\":true}",
                ),
                LaunchIntentState.unknown,
            )
            MainViewModel::class.java.getDeclaredField("mutableState").apply {
                isAccessible = true
            }.get(viewModel).let { it as kotlinx.coroutines.flow.MutableStateFlow<MainUiState> }
                .value = MainUiState(unknownLaunchIntents = listOf(record))
            DashboardActivity::class.java.getDeclaredMethod(
                "handleLaunchIntentOutcome",
                ApiResult::class.java,
                String::class.java,
                Scope::class.java,
                com.lateapex.collie.data.ScopedReadContext::class.java,
            ).apply {
                isAccessible = true
                invoke(activity, ApiResult.Success(CreateResponse(ok = false, error = "receipt write failed", code = "launch.outcome_unknown"), 200), record.intent.requestId, scope, context)
            }

            val sheet = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val labels = collectText(sheet.window!!.decorView)
            assertTrue(labels.any { it.contains(record.intent.requestId) })
            assertTrue(labels.any { it.contains("If the bridge lost its receipt, this may create another pane") })
            assertTrue(labels.contains(activity.getString(R.string.launch_retry_same_request)))
            assertTrue(labels.contains(activity.getString(R.string.launch_abandon_request)))
            findTextView(sheet.window!!.decorView, activity.getString(R.string.launch_abandon_request))!!.performClick()
            val confirmation = ShadowDialog.getLatestDialog()
            assertTrue(collectText(confirmation.window!!.decorView).any { it.contains("Abandoning removes the saved request and permits a replacement") })
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    fun workspaceWorktreeUnknownOutcomeUsesTheSameBoundedRecoverySheet() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val owner = unknownPresentationRepository(app)
        val controller = Robolectric.buildActivity(DashboardActivity::class.java, Intent(app, DashboardActivity::class.java))
        controller.create()
        val repository = LegacyFixtureDependencies.activityBoundRepository(app.container, owner, controller.get())
        val activity = controller.start().resume().get()
        try {
            val viewModel = DashboardActivity::class.java.getDeclaredField("viewModel").apply { isAccessible = true }.get(activity) as MainViewModel
            val scope = viewModel.currentScope
            val context = repository.readContext(scope)!!
            val requestId = "77777777-7777-4777-8777-777777777777"
            val record = StoredLaunchIntent(
                FrozenLaunchIntent(
                    requestId = requestId,
                    origin = context.key.origin,
                    mount = context.key.origin,
                    connectionGeneration = context.key.connectionGeneration,
                    pairedDeviceIdentity = context.key.pairedDeviceIdentity,
                    leadEpoch = context.key.leadEpoch,
                    host = context.key.host,
                    session = context.key.session,
                    subjectIdentity = context.key.subjectIdentity,
                    operation = "worktree.create",
                    targetIdentity = "workspace-opaque-7",
                    confirmedNoPrompts = false,
                    canonicalBody = "{\"branch\":\"feature/native\",\"requestId\":\"$requestId\"}",
                ),
                LaunchIntentState.unknown,
            )
            MainViewModel::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
                .get(viewModel).let { it as kotlinx.coroutines.flow.MutableStateFlow<MainUiState> }
                .value = MainUiState(unknownLaunchIntents = listOf(record))

            DashboardActivity::class.java.getDeclaredMethod(
                "handleWorktreeIntentOutcome",
                ApiResult::class.java,
                String::class.java,
                Scope::class.java,
                com.lateapex.collie.data.ScopedReadContext::class.java,
            ).apply {
                isAccessible = true
                invoke(activity, ApiResult.Success(WorktreeOpenResponse(ok = false, code = "launch.outcome_unknown"), 200), requestId, scope, context)
            }

            val sheet = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val labels = collectText(sheet.window!!.decorView)
            assertTrue(labels.contains(activity.getString(R.string.launch_retry_same_request)))
            assertTrue(labels.contains(activity.getString(R.string.launch_abandon_request)))
            assertTrue(labels.any { it.contains(requestId) })
        } finally { controller.pause().stop().destroy() }
    }

    private fun unknownPresentationRepository(app: CollieApplication): SavedFixtureOwner {
        val api = object : com.lateapex.collie.network.CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun config(connection: Connection, scope: Scope): ApiResult<com.lateapex.collie.network.BridgeConfigResponse> =
                ApiResult.Failure(com.lateapex.collie.network.ApiFailure.Network("Controlled presentation fixture"))
            override suspend fun refresh(connection: Connection, scope: Scope): ApiResult<com.lateapex.collie.network.ActionResponse> =
                ApiResult.Failure(com.lateapex.collie.network.ApiFailure.Network("Controlled presentation fixture"))
            override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<com.lateapex.collie.network.SnapshotResponse> =
                ApiResult.Failure(com.lateapex.collie.network.ApiFailure.Network("Controlled presentation fixture"))
        }
        val connection = Connection(CollieOrigin("https://collie.example/"), "phone", "paired-token")
        val responseFixture = com.lateapex.collie.data.CollieRepository(api, object : com.lateapex.collie.data.ConnectionStore {
            override val connection = kotlinx.coroutines.flow.MutableStateFlow<Connection?>(connection)
            override fun save(connection: Connection) { this.connection.value = connection }
            override fun clear() { this.connection.value = null }
        }, app.container.originValidator, launchIntentStore = app.container.launchIntentStore)
        val owner = legacyActivityFixture.installRepository(responseFixture)
        responseFixture.dispose()
        return owner
    }

    private fun launchDashboardWithWorktreeRepos(repos: List<WorkspaceSummary>): DashboardActivity {
        val activity = Robolectric.buildActivity(
            DashboardActivity::class.java,
            Intent(ApplicationProvider.getApplicationContext(), DashboardActivity::class.java),
        ).create().start().resume().get()
        DashboardActivity::class.java.getDeclaredField("latestShellState").apply {
            isAccessible = true
        }.set(
            activity,
            MainUiState(
                configured = true,
                paired = true,
                writeAuthorized = true,
                snapshot = com.lateapex.collie.network.SnapshotResponse(
                    bridge = "connected",
                    agents = emptyList(),
                    shellPanes = emptyList(),
                    workspaces = repos,
                    tabs = emptyList(),
                    ts = 1,
                ),
            ),
        )
        return activity
    }

    private fun repo(label: String) = WorkspaceSummary(
        workspaceId = label,
        number = 1,
        label = label,
        focused = false,
        activeTabId = "",
        tabCount = 0,
        paneCount = 0,
        repoRoot = "/repos/$label",
        isWorktree = false,
    )

    private fun collectText(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { collectText(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun findTextView(view: View, text: String): TextView? {
        if (view is TextView && view.text.toString() == text) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) findTextView(view.getChildAt(index), text)?.let { return it }
        }
        return null
    }

    @Test
    fun unreachableServerReadsAsWaitingNotAsAnUnauthorisedDevice() {
        val activity = Robolectric.buildActivity(
            DashboardActivity::class.java,
            Intent(ApplicationProvider.getApplicationContext(), DashboardActivity::class.java),
        ).create().get()
        val render = DashboardActivity::class.java.getDeclaredMethod("render", MainUiState::class.java).apply { isAccessible = true }
        val banner = activity.findViewById<android.widget.TextView>(R.id.dashboard_read_only_banner)

        render.invoke(activity, MainUiState(configured = true, paired = true, writeAuthorized = false, snapshotFailed = true, error = "Can't reach Collie"))
        assertEquals(View.VISIBLE, banner.visibility)
        assertEquals(activity.getString(R.string.read_only_unreachable), banner.text.toString())

        render.invoke(activity, MainUiState(configured = true, paired = true, writeAuthorized = false, snapshot = com.lateapex.collie.network.SnapshotResponse(bridge = "collie", agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1L)))
        assertEquals(activity.getString(R.string.read_only_device_unauthorised), banner.text.toString())
    }
}
