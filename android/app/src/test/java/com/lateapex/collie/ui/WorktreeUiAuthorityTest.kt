package com.lateapex.collie.ui

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.network.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class WorktreeUiAuthorityTest {
    private lateinit var legacyActivityFixture: LegacyActivityFixture
    @org.junit.Before fun installLegacyActivityDestinationFixture() {
        legacyActivityFixture = LegacyActivityFixture(androidx.test.core.app.ApplicationProvider.getApplicationContext<com.lateapex.collie.CollieApplication>())
    }
    @org.junit.After fun releaseLegacyActivityDestinationFixture() { legacyActivityFixture.close() }

    @Before fun bindCurrentAndroidMainLooper() {
        // PAUSED Robolectric replaces its main Looper between method sandboxes. The
        // coroutine Main dispatcher is otherwise cached for the previous Handler.
        // Preserve actual Android Main dispatch/ACK rather than running UI work off-main.
        Dispatchers.setMain(Handler(Looper.getMainLooper()).asCoroutineDispatcher("worktree-fixture-main"))
    }

    @After fun restoreMainDispatcher() { Dispatchers.resetMain() }

    // These actual shown-dialog cases use Android's native matrix backend. The SDK 37 legacy
    // graphics backend kept Looper.idle() traversing the sheet indefinitely (run 18 thread dumps).
    // Keep the real Main Handler, lifecycle, callbacks and journal checks unchanged.
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun plainSpaceHeldFoldersCannotRepaintStoppedOriginalForm(): Unit = runBlocking {
        withMain(holdFolders = true) { f ->
            showPlainSpace(f)
            val dialog = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val body = dialog.window!!.decorView
            val input = texts(body).filterIsInstance<EditText>().first()
            input.setText("/private-original-folder")
            val create = texts(body).single { it.text.toString() == f.activity.getString(R.string.action_create) }
            val queuedCreate = capturedClick(create)
            assertEquals(1, f.plain.folderCalls)
            f.controller.pause().stop()
            assertEquals("", input.text.toString())
            assertFalse(dialog.isShowing)
            f.controller.start().resume()
            awaitCurrentRoot(f)
            f.plain.folderReply.complete(FoldersResponse(listOf("/held-original-favourite"), emptyList(), "/held-original-home"))
            shadowOf(Looper.getMainLooper()).idle()
            queuedCreate.onClick(create)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(texts(body).any { it.text.contains("held-original") })
            assertFalse(dialog.isShowing)
            assertEquals(0, f.plain.creates)
            assertEquals(0, f.plain.stars)
            assertTrue(f.app.container.launchIntentStore.all(f.launchRoute).isEmpty())
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun folderStarFailureStaysVisibleInTheOpenSheetAndClearsOnRetry(): Unit = runBlocking {
        withMain { f ->
            showPlainSpace(f)
            val dialog = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val body = dialog.window!!.decorView
            val star = texts(body).single { it.text.toString() == f.activity.getString(R.string.folder_star) }
            val failure = ApiFailure.Network("offline")
            f.plain.starFailure = failure
            star.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(dialog.isShowing)
            val message = f.activity.getString(R.string.folder_star_failed, MainViewModel.describe(f.activity.resources, failure))
            val feedback = texts(body).single { it.text.toString() == message }
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, feedback.accessibilityLiveRegion)
            assertEquals(View.VISIBLE, feedback.visibility)
            // A transport failure invalidates write access until the next successful snapshot.
            // Run one regular idle-dashboard poll, then retry from the same visible form.
            assertFalse(f.repository.writesAllowed())
            f.plain.starFailure = null
            awaitCurrentRoot(f, advanceOnePollMs = 12_000L)
            assertTrue(dialog.isShowing)
            assertEquals(message, feedback.text.toString())
            star.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, f.plain.stars)
            assertFalse(texts(body).any { it.text.toString() == message })
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun spaceWorkspaceFormStopsWithItsOriginalSpaceAndCannotDispatchSavedClicks(): Unit = runBlocking {
        withMain { f ->
            val intent = f.owner.envelope(NavigationTarget(NavigationTargetKind.WORKSPACE, Scope(), workspaceId = "root"))
                .putOn(Intent(f.app, SpaceActivity::class.java))
            val controller = Robolectric.buildActivity(SpaceActivity::class.java, intent).create().start().resume()
            try {
                val activity = controller.get()
                val main = shadowOf(Looper.getMainLooper())
                main.idle()
                val show = SpaceActivity::class.java.getDeclaredMethod("showNewWorkspace").apply { isAccessible = true }
                show.invoke(activity)
                main.idle()
                val dialog = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
                val body = dialog.window!!.decorView
                val create = texts(body).single { it.text.toString() == activity.getString(R.string.action_create) }
                val queuedCreate = capturedClick(create)
                val star = texts(body).single { it.text.toString() == activity.getString(R.string.folder_star) }
                val queuedStar = capturedClick(star)
                val input = texts(body).filterIsInstance<EditText>().last()
                texts(body).single { it.text.toString() == "/original-recent" }.performClick()
                assertEquals("/original-recent", input.text.toString())
                controller.pause().stop()
                assertFalse(dialog.isShowing)
                assertEquals("", input.text.toString())
                controller.start().resume()
                main.idle()
                queuedCreate.onClick(create)
                queuedStar.onClick(star)
                main.idle()
                assertEquals(0, f.plain.creates)
                assertEquals(0, f.plain.stars)
                show.invoke(activity)
                main.idle()
                val fresh = (ShadowDialog.getLatestDialog() as CollieBottomSheetDialog).window!!.decorView
                texts(fresh).single { it.text.toString() == "/original-recent" }.performClick()
                texts(fresh).single { it.text.toString() == activity.getString(R.string.action_create) }.performClick()
                main.idle()
                assertEquals(1, f.plain.creates)
                assertEquals("/original-recent", f.plain.createdCwd)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun plainSpaceQueuedCreateStarAndSelectionExpireAtStopWhileFreshFormStillWorks(): Unit = runBlocking {
        withMain { f ->
            showPlainSpace(f)
            val old = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val input = texts(old.window!!.decorView).filterIsInstance<EditText>().first()
            input.setText("/old-private-cwd")
            val create = texts(old.window!!.decorView).single { it.text.toString() == f.activity.getString(R.string.action_create) }
            val star = texts(old.window!!.decorView).single { it.text.toString() == f.activity.getString(R.string.folder_star) }
            val select = texts(old.window!!.decorView).single { it.text.toString() == "/original-recent" }
            val queuedCreate = capturedClick(create)
            val queuedStar = capturedClick(star)
            val queuedSelect = capturedClick(select)
            f.controller.pause().stop()
            f.controller.start().resume()
            awaitCurrentRoot(f)
            queuedCreate.onClick(create); queuedStar.onClick(star); queuedSelect.onClick(select)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("", input.text.toString())
            assertEquals(0, f.plain.creates)
            assertEquals(0, f.plain.stars)
            showPlainSpace(f)
            val fresh = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            texts(fresh.window!!.decorView).single { it.text.toString() == f.activity.getString(R.string.folder_star) }.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, f.plain.stars)
            texts(fresh.window!!.decorView).filterIsInstance<EditText>().first().setText("/fresh-cwd")
            texts(fresh.window!!.decorView).single { it.text.toString() == f.activity.getString(R.string.action_create) }.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, f.plain.creates)
            assertEquals("/fresh-cwd", f.plain.createdCwd)
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun unknownQueuedRetryAndAbandonCannotReadDispatchOrAcknowledgeAfterStopResume(): Unit = runBlocking {
        withMain { f ->
            val record = seedUnknownLaunch(f)
            val notice = f.activity.findViewById<TextView>(R.id.dashboard_error_text)
            assertEquals(View.VISIBLE, notice.visibility)
            assertTrue(notice.performClick())
            val original = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val retry = texts(original.window!!.decorView).single { it.text.toString() == f.activity.getString(R.string.launch_retry_same_request) }
            val abandon = texts(original.window!!.decorView).single { it.text.toString() == f.activity.getString(R.string.launch_abandon_request) }
            val queuedRetry = capturedClick(retry)
            val queuedAbandon = capturedClick(abandon)
            abandon.performClick()
            val confirmation = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            val queuedPositive = capturedPositive(confirmation)
            f.controller.pause().stop()
            assertFalse(original.isShowing)
            assertFalse(confirmation.isShowing)
            assertTrue(texts(original.window!!.decorView).none { it.text.contains(record.intent.requestId) })
            f.controller.start().resume()
            awaitCurrentRoot(f)
            val reads = f.counters[3]
            queuedRetry.onClick(retry)
            queuedAbandon.onClick(abandon)
            queuedPositive.onClick(confirmation, androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(reads, f.counters[3])
            assertEquals(0, f.plain.launches)
            assertEquals(record, f.app.container.launchIntentStore.get(f.launchRoute, record.intent.requestId))
            assertFalse(ShadowDialog.getLatestDialog().isShowing)
            // A fresh deliberate review can still acknowledge this exact unchanged receipt.
            showUnknownLaunch(f, record)
            val fresh = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            texts(fresh.window!!.decorView).single { it.text.toString() == f.activity.getString(R.string.launch_abandon_request) }.performClick()
            (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(f.app.container.launchIntentStore.get(f.launchRoute, record.intent.requestId))
            assertEquals(0, f.plain.launches)
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun mainLauncherQueuedNoPromptsConfirmationCannotReserveOrDispatchAfterStopResume(): Unit = runBlocking {
        withMain { f ->
            val launcher = Launcher(command = "codex --dangerously-bypass-approvals-and-sandbox", label = "private-launch", cwd = "/private-launch-cwd", noPrompts = true)
            DashboardActivity::class.java.getDeclaredMethod("launch", Launcher::class.java).apply { isAccessible = true }.invoke(f.activity, launcher)
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val start = texts(dialog.window!!.decorView).single { it.text.toString() == f.activity.getString(R.string.launch_no_prompts_start) }
            val queued = capturedClick(start)
            f.controller.pause().stop()
            assertFalse(dialog.isShowing)
            assertTrue(texts(dialog.window!!.decorView).none { it.text.contains("private-launch") })
            f.controller.start().resume()
            awaitCurrentRoot(f)
            queued.onClick(start)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, f.plain.launches)
            assertTrue(f.app.container.launchIntentStore.all(f.launchRoute).isEmpty())
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun dispatchedMainLaunchStoppedBeforeLostReplyKeepsOriginalUnknownWithoutReopeningRecovery(): Unit = runBlocking {
        withMain(holdLaunch = true) { f ->
            val previousDialog = ShadowDialog.getLatestDialog()
            val launcher = Launcher(command = "codex", label = "original-launch", cwd = "/original-cwd")
            DashboardActivity::class.java.getDeclaredMethod("launch", Launcher::class.java).apply { isAccessible = true }.invoke(f.activity, launcher)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(f.plain.launchEntered.isCompleted)
            val pending = f.app.container.launchIntentStore.all(f.launchRoute).single()
            assertEquals(com.lateapex.collie.data.LaunchIntentState.pending, pending.state)
            assertTrue(pending.intent.canonicalBody.contains("/original-cwd"))
            f.controller.pause().stop()
            f.controller.start().resume()
            awaitCurrentRoot(f)
            f.plain.launchReply.complete(ApiResult.Failure(ApiFailure.Network("controlled original reply lost")))
            shadowOf(Looper.getMainLooper()).idle()
            val unknown = f.app.container.launchIntentStore.get(f.launchRoute, pending.intent.requestId)!!
            assertEquals(pending.intent, unknown.intent)
            assertEquals(com.lateapex.collie.data.LaunchIntentState.unknown, unknown.state)
            assertEquals(1, f.plain.launches)
            assertSame(previousDialog, ShadowDialog.getLatestDialog())
        }
    }

    private fun capturedClick(view: View): View.OnClickListener =
        org.robolectric.shadows.ShadowView::class.java.getMethod("getOnClickListener").invoke(shadowOf(view)) as View.OnClickListener

    private fun capturedPositive(dialog: androidx.appcompat.app.AlertDialog): android.content.DialogInterface.OnClickListener {
        val controller = androidx.appcompat.app.AlertDialog::class.java.getDeclaredField("mAlert").apply { isAccessible = true }.get(dialog)
        val message = controller.javaClass.getDeclaredField("mButtonPositiveMessage").apply { isAccessible = true }.get(controller) as android.os.Message
        return message.obj as android.content.DialogInterface.OnClickListener
    }

    private fun showPlainSpace(f: Fixture) {
        DashboardActivity::class.java.getDeclaredMethod("showPlainSpaceDialog", Scope::class.java).apply { isAccessible = true }.invoke(f.activity, Scope())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun showUnknownLaunch(f: Fixture, record: com.lateapex.collie.data.StoredLaunchIntent) {
        DashboardActivity::class.java.getDeclaredMethod("showUnknownLaunchIntent", com.lateapex.collie.data.StoredLaunchIntent::class.java)
            .apply { isAccessible = true }.invoke(f.activity, record)
    }

    private fun seedUnknownLaunch(f: Fixture): com.lateapex.collie.data.StoredLaunchIntent {
        val store = f.app.container.launchIntentStore
        val context = f.repository.readContext(Scope())!!
        val intent = com.lateapex.collie.data.FrozenLaunchIntent(
            requestId = "34343434-3434-4343-8343-343434343434", origin = context.key.origin, mount = context.key.origin,
            connectionGeneration = context.key.connectionGeneration, pairedDeviceIdentity = context.key.pairedDeviceIdentity,
            leadEpoch = context.key.leadEpoch, host = context.key.host, session = context.key.session,
            subjectIdentity = context.key.subjectIdentity, operation = "launch", confirmedNoPrompts = false,
            canonicalBody = """{"requestId":"34343434-3434-4343-8343-343434343434","shell":true}""",
            credentialIncarnation = context.connectionIncarnation, savedServerRoute = context.savedServerCustodyRoute(),
        )
        assertTrue(store.reserve(f.launchRoute, intent) is com.lateapex.collie.data.ReserveIntentResult.Reserved)
        val record = store.transition(f.launchRoute, intent.requestId, intent.bodySha256, com.lateapex.collie.data.LaunchIntentState.unknown)!!
        val model = DashboardActivity::class.java.getDeclaredField("viewModel").apply { isAccessible = true }.get(f.activity) as MainViewModel
        model.refreshLaunchIntentState(Scope())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(record, model.state.value.unknownLaunchIntents.single())
        return record
    }

    @Test fun savedCopyAndConnectionRetryReadFreshSnapshots(): Unit = runBlocking {
        withMain { f ->
            val activity = f.activity
            val render = DashboardActivity::class.java.getDeclaredMethod("render", MainUiState::class.java)
                .apply { isAccessible = true }
            val actor = requireNotNull(f.repository.readContext(Scope()))
            val scope = RetainedReadScope(actor.custodyOwner, requireNotNull(actor.connectionIncarnation),
                null, null, null, savedServerRoute = actor.savedServerCustodyRoute())
            val now = System.currentTimeMillis()
            val saved = MainUiState(configured = true, paired = true, snapshotFailed = true,
                savedCopy = SavedCopyProvenance(scope, now - 1000, now + 60000))
            val model = DashboardActivity::class.java.getDeclaredField("viewModel")
                .apply { isAccessible = true }.get(activity) as MainViewModel
            fun retry(id: Int, swipe: Boolean = false) {
                val count = f.counters[3]
                val action = activity.findViewById<View>(id)
                assertEquals(View.VISIBLE, action.visibility)
                if (swipe) {
                    val listener = androidx.swiperefreshlayout.widget.SwipeRefreshLayout::class.java
                        .getDeclaredField("mListener").apply { isAccessible = true }.get(action)
                    (listener as androidx.swiperefreshlayout.widget.SwipeRefreshLayout.OnRefreshListener).onRefresh()
                } else assertTrue(action.performClick())
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while ((f.counters[3] == count || model.state.value.refreshing) && System.nanoTime() < deadline) {
                    shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
                    Thread.sleep(5)
                }
                assertFalse(model.state.value.refreshing)
                assertTrue("Expected a new snapshot after ${activity.resources.getResourceEntryName(id)}", f.counters[3] > count)
                awaitCurrentRoot(f)
            }
            retry(R.id.swipe_refresh, swipe = true)
            render.invoke(activity, saved)
            retry(R.id.dashboard_read_only_banner)
            val health = DashboardActivity::class.java.getDeclaredField("connectionHealth")
                .apply { isAccessible = true }.get(activity) as DashboardConnectionHealth
            val lost = System.currentTimeMillis() - DashboardConnectionHealth.LOST_MS - 1
            health.markLive(lost)
            health.markWake(lost)
            render.invoke(activity, saved.copy(savedCopy = null))
            retry(R.id.dashboard_connection_retry)
        }
    }

    @Test fun dashboardDestinationsAndPanePinsUseTheDisplayedWorkspace(): Unit = runBlocking {
        val pane = PaneSummary("root:p1", "root", "root", 1, "tab", "codex", AgentStatus.IDLE,
            "/repo", false, lastSeenAt = 1L)
        withMain(pane = pane) { f ->
            val activity = f.activity
            fun click(id: Int) {
                val button = activity.findViewById<View>(id)
                assertTrue(button.isEnabled)
                assertTrue(button.performClick())
            }
            fun destination(type: Class<*>) {
                val intent = requireNotNull(shadowOf(activity).nextStartedActivity)
                assertEquals(type.name, intent.component?.className)
                assertTrue(intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
            }
            click(R.id.dashboard_organize_button)
            destination(OrganizeSpacesActivity::class.java)
            click(R.id.new_workflow_button)
            destination(NewActivity::class.java)
            click(R.id.dashboard_changes_button)
            val picker = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            val list = picker.listView
            assertEquals("root", list.adapter.getItem(0))
            assertTrue(list.performItemClick(list.adapter.getView(0, null, list), 0, 0L))
            destination(ChangesActivity::class.java)
            val open = DashboardActivity::class.java.getDeclaredMethod("showPanePinAction", PaneSummary::class.java)
                .apply { isAccessible = true }
            for (label in listOf(R.string.pane_pin, R.string.pane_unpin)) {
                open.invoke(activity, pane)
                val sheet = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
                val action = texts(sheet.window!!.decorView).single { it.text.toString() == activity.getString(label) }
                assertTrue(action.performClick())
                assertFalse(sheet.isShowing)
            }
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun machineChoiceOpensEachSpaceFormWithoutDispatchingAWrite(): Unit = runBlocking {
        withMain(multipleHosts = true) { f ->
            assertTrue(f.activity.findViewById<View>(R.id.host_switcher).performClick())
            val hosts = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val details = texts(hosts.window!!.decorView)
                .single { it.text.toString() == f.activity.getString(R.string.dashboard_pack_details) }
            assertTrue(generateSequence(details as View) { it.parent as? View }.first { it.isClickable }.performClick())
            assertFalse(hosts.isShowing)
            assertEquals(PackActivity::class.java.name, shadowOf(f.activity).nextStartedActivity.component?.className)
            val action = DashboardActivity::class.java.getDeclaredMethod("showNewSpace").apply { isAccessible = true }
            for (mode in listOf(R.string.space_mode_plain, R.string.space_mode_worktree)) {
                action.invoke(f.activity)
                val chooser = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
                val lead = texts(chooser.window!!.decorView).first { it.text.toString() == "Lead" }
                val row = generateSequence(lead as View) { it.parent as? View }.first { it.isClickable }
                assertTrue(row.performClick())
                val choice = texts(chooser.window!!.decorView).single { it.text.toString() == f.activity.getString(mode) }
                assertTrue(choice.isEnabled)
                assertTrue(choice.performClick())
                shadowOf(Looper.getMainLooper()).idle()
                val form = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
                assertFalse(chooser.isShowing)
                assertTrue(form.isShowing)
                if (mode == R.string.space_mode_worktree) {
                    assertNotNull(form.findViewById<View>(R.id.worktree_branch_input))
                    val group = form.findViewById<ViewGroup>(R.id.worktree_repo_group)!!
                    val second = group.getChildAt(1) as android.widget.Button
                    assertEquals("second", second.text.toString())
                    second.performClick()
                    assertTrue((second as android.widget.Checkable).isChecked)
                }
                else assertTrue(texts(form.window!!.decorView).filterIsInstance<EditText>()
                    .any { it.hint.toString() == f.activity.getString(R.string.space_directory_optional) })
                form.dismiss()
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertEquals(0, f.creates[0])
            assertEquals(0, f.plain.creates)
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun targetRadioAndConfirmationSendTheChosenWorktreeOnlyOnce(): Unit = runBlocking {
        withMain { f ->
            f.activity.startWorktreeFlowForTest()
            val form = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            form.findViewById<EditText>(R.id.worktree_branch_input)!!.setText("review-branch")
            texts(form.window!!.decorView).single { it.text.toString() == f.activity.getString(R.string.action_create) }.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val review = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            assertNotSame(form, review)
            assertEquals(0, f.creates[0])
            val controls = texts(review.window!!.decorView)
            val shell = controls.filterIsInstance<android.widget.RadioButton>().single {
                it.text.toString() == f.activity.getString(R.string.launch_target_shell)
            }
            shell.performClick()
            assertTrue(shell.isChecked)
            val confirm = controls.single { it.text.toString() == f.activity.getString(R.string.worktree_plan_create) }
            val gesture = capturedClick(confirm)
            assertTrue(confirm.performClick())
            gesture.onClick(confirm)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, f.creates[0])
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun linkedWorktreeRequiresForceReviewAndSeparateFinalConfirmation() = reviewForcedRemoval(true)

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun forceReviewStopsBeforePlanningWhenTheSnapshotWithdrawsPermission() = reviewForcedRemoval(false)

    private fun reviewForcedRemoval(authorized: Boolean): Unit = runBlocking {
        withMain { f ->
            f.activity.worktreeLister = { _, _ -> ApiResult.Success(WorktreeListResponse(true, worktrees = listOf(
                Worktree("/repo/topic", "topic", "linked", linked = true, prunable = false),
            )), 200) }
            f.activity.startWorktreeFlowForTest()
            val form = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val label = f.activity.getString(R.string.worktree_remove_label, "topic")
            assertTrue(texts(form.window!!.decorView).single { it.text.toString() == label }.performClick())
            shadowOf(Looper.getMainLooper()).idle()
            val force = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertEquals(0, f.removals[0])
            f.plain.snapshotAuthorized = authorized
            val snapshotsBeforeReview = f.counters[3]
            assertFalse(f.repository.writesAllowed())
            force.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(f.counters[3] > snapshotsBeforeReview)
            if (!authorized) {
                assertFalse(f.repository.writesAllowed())
                assertFalse(f.forcedEntered.isCompleted)
                assertEquals(0, f.removals[0])
                assertFalse(force.isShowing)
                return@withMain
            }
            assertTrue(f.forcedEntered.isCompleted)
            assertTrue(f.repository.writesAllowed())
            f.forcedReply.complete(WorktreeRemovePlanResponse(true, 1, "linked", "topic", "/repo/topic", "/repo",
                "topic", 1, true, 0, "force-plan", System.currentTimeMillis() + 50_000, false))
            shadowOf(Looper.getMainLooper()).idle()
            val confirm = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertNotSame(force, confirm)
            assertEquals(0, f.removals[0])
            confirm.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, f.removals[0])
        }
    }

    @Test fun stoppedActualMainFormWipesRetainedInputsAndOldClickCannotPlanButFreshFormCanRead(): Unit = runBlocking {
        withMain { fixture ->
            val a = fixture.activity
            awaitCurrentRoot(fixture)
            a.startWorktreeFlowForTest()
            val dialog = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val input = dialog.findViewById<EditText>(R.id.worktree_branch_input)!!
            input.setText("private-branch")
            val create = texts(dialog.window!!.decorView).single { it.text.toString() == a.getString(R.string.action_create) }
            val reads = fixture.lists
            fixture.controller.pause().stop()
            assertEquals("", input.text.toString())
            assertFalse(dialog.isShowing)
            create.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, fixture.plans)
            fixture.controller.start().resume()
            awaitCurrentRoot(fixture)
            a.startWorktreeFlowForTest()
            assertTrue((ShadowDialog.getLatestDialog() as CollieBottomSheetDialog).isShowing)
            assertTrue(fixture.lists > reads)
        }
    }

    @Test fun actualEmptyRepositoryChoiceRefusesWithoutConstructingAFormOrPlanning(): Unit = runBlocking {
        withMain { fixture ->
            val activity = fixture.activity
            val method = DashboardActivity::class.java.getDeclaredMethod("chooseWorktreeRepo", List::class.java, Scope::class.java).apply { isAccessible = true }
            val previous = ShadowDialog.getLatestDialog()
            method.invoke(activity, emptyList<WorkspaceSummary>(), Scope())
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(previous, ShadowDialog.getLatestDialog())
            assertEquals(0, fixture.plans)
            assertEquals(0, fixture.creates[0])
            assertEquals(0, fixture.removals[0])
        }
    }

    @Test fun offMainSameObjectRecommitAfterClearAcknowledgesCopiedFormRetirementAndNeverBorrowsFreshOwner(): Unit = runBlocking {
        withMain { f ->
            val snapshotsBeforeReplacement = f.counters[3]
            f.activity.startWorktreeFlowForTest()
            val old = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            val input = old.findViewById<EditText>(R.id.worktree_branch_input)!!
            input.setText("retired-secret")
            val create = texts(old.window!!.decorView).single { it.text.toString() == f.activity.getString(R.string.action_create) }
            val original = f.repository.readContext()!!
            val pool = Executors.newSingleThreadExecutor()
            try {
                val replaced = pool.submit<SavedFixtureOwner> {
                    assertTrue(runBlocking { f.repository.disconnect(original) })
                    val cleared = f.app.container.serverRegistry.find(f.owner.serverId)!!
                    assertNull(cleared.activeConnection)
                    val witness = ServerConnectionWitness(cleared.serverId, cleared.credentialRevision, cleared.credentialIncarnationId, null)
                    val result = f.app.container.serverRemovalCoordinator.replaceCredential(witness, f.connection)
                    f.captureSuccessor(result, f.connection)
                }
                val successor = awaitFutureOnMain(replaced)
                joinAuthorityFrontier(f)
                assertFalse(old.isShowing); assertEquals("", input.text.toString())
                create.performClick(); shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, f.plans)
                assertNull("Original task cannot attach even the same Connection object under a fresh incarnation", f.repository.readContext())
                assertNotEquals(f.owner.credentialIncarnation, successor.credentialIncarnation)
                withDashboard(f, successor) { fresh ->
                    awaitCurrentRoot(fresh)
                    assertTrue("Successor needs its own accepted snapshot", f.counters[3] > snapshotsBeforeReplacement)
                    fresh.activity.startWorktreeFlowForTest()
                    assertTrue((ShadowDialog.getLatestDialog() as CollieBottomSheetDialog).isShowing)
                }
            } finally { pool.shutdownNow() }
        }
    }

    @Test fun actualForceReviewHeldAcrossReplacementCannotReopenOrDispatchAndFreshOwnerStillReads(): Unit = runBlocking {
        withMain { f ->
            val actor = f.repository.readContext()!!
            val lease = WorktreeUiLease(f.activity, f.repository, actor)
            DashboardActivity::class.java.declaredMethods.single { it.name == "confirmRemoveWorktree" }.apply { isAccessible = true }
                .invoke(f.activity, "linked", "topic", "/repo/topic", Scope(), lease)
            shadowOf(Looper.getMainLooper()).idle()
            val force = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertTrue(force.isShowing)
            val button = force.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            assertEquals(f.activity.getString(R.string.worktree_force_review), button.text.toString())
            button.performClick(); shadowOf(Looper.getMainLooper()).idle()
            assertTrue(f.forcedEntered.isCompleted)
            val (successor, _) = f.successor(Connection(f.connection.origin, "replacement", "replacement-fixture"))
            assertFalse(force.isShowing)
            f.forcedReply.complete(WorktreeRemovePlanResponse(true, 1, "linked", "topic", "/repo/topic", "/repo", "topic", 1, true, 0, "force-plan", System.currentTimeMillis() + 60_000, false))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(force.isShowing)
            assertEquals(0, f.removals[0]); assertFalse(f.repository.isCurrent(actor))
            assertNull(f.repository.readContext())
            withDashboard(f, successor) { fresh ->
                val b = fresh.repository.readContext()!!
                assertTrue(fresh.repository.folders(Scope(), b) is ApiResult.Success)
                assertEquals(successor.serverId, b.committedServerId)
                assertEquals(successor.credentialIncarnation, b.connectionIncarnation)
            }
        }
    }

    @Test fun delayedOldNewFormCleanupWipesItsActualReviewButPreservesFreshOwnerFormAndGesture(): Unit = runBlocking {
        withMain { f ->
            val old = newFormScreen(f)
            val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
            val pool = Executors.newSingleThreadExecutor()
            val blocker = old.repository.onReadContextInvalidated { reason ->
                if (reason == AuthorityInvalidation.CONNECTION_CHANGED) {
                    entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS))
                }
            }
            var fresh: NewFormScreen? = null
            try {
                old.input("cwd").setText("/repo"); old.input("worktreeBranch").setText("old-topic"); old.toggle.isChecked = true
                assertEquals("Manual repository survives actual toggle", "/repo", old.input("cwd").text.toString())
                assertTrue(old.launch.isEnabled); old.launch.performClick(); shadowOf(Looper.getMainLooper()).idle()
                val oldReview = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                assertTrue(oldReview.isShowing)
                val retainedBody = texts(oldReview.window!!.decorView).first { it.text.toString().contains("old-topic") }
                val oldCreate = oldReview.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                assertEquals(1, f.plans)
                val original = old.repository.readContext()!!
                val (successor, result) = f.successor(Connection(f.connection.origin, "fresh-owner", "fresh-owner-token"), interrupted = true)
                val retirement = requireNotNull(result.retirement)
                assertFalse(retirement.complete)
                val delivery = pool.submit { f.app.container.serverRemovalCoordinator.retry(retirement.operationId) }
                awaitLatchOnMain(entered)
                val bScreen = newFormScreen(f, successor).also { fresh = it }
                val b = bScreen.repository.readContext()!!
                assertFalse(old.repository.isCurrent(original)); assertNull(old.repository.readContext())
                assertTrue(bScreen.repository.isCurrent(b))
                bScreen.input("cwd").setText("/repo"); bScreen.input("worktreeBranch").setText("fresh-topic")
                bScreen.toggle.isChecked = true // B deliberately chooses worktree mode in its own form.
                texts(bScreen.activity.window.decorView).filterIsInstance<android.widget.RadioButton>().first { it.isEnabled }.performClick()
                assertEquals("Fresh owner's manual repository survives target choice", "/repo", bScreen.input("cwd").text.toString())
                assertTrue(bScreen.launch.isEnabled)
                release.countDown(); awaitFutureOnMain(delivery); joinAuthorityFrontier(f)
                assertFalse(oldReview.isShowing); assertEquals("", retainedBody.text.toString())
                assertEquals("/repo", bScreen.input("cwd").text.toString()); assertEquals("fresh-topic", bScreen.input("worktreeBranch").text.toString())
                assertTrue(bScreen.launch.isEnabled)
                oldCreate.performClick(); shadowOf(Looper.getMainLooper()).idle(); assertEquals(0, f.creates[0])
                bScreen.launch.performClick(); shadowOf(Looper.getMainLooper()).idle()
                val freshReview = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                assertNotSame(oldReview, freshReview); assertTrue(freshReview.isShowing)
                assertTrue(texts(freshReview.window!!.decorView).any { it.text.toString().contains("fresh-topic") })
                assertEquals(2, f.plans); assertEquals(0, f.creates[0])
            } finally {
                release.countDown(); blocker.close(); pool.shutdownNow()
                fresh?.controller?.pause()?.stop()?.destroy(); old.controller.pause().stop().destroy()
            }
        }
    }

    @Test fun repeatedCurrentMainCancelAndSupersededFormsReleaseCopiesAndSubscriptionsWhileResumed(): Unit = runBlocking {
        withMain { f ->
            awaitCurrentRoot(f)
            repeat(24) {
                f.activity.startWorktreeFlowForTest()
                val old = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
                val input = old.findViewById<EditText>(R.id.worktree_branch_input)!!
                input.setText("private-current-$it")
                assertEquals(1, WorktreeUiLease.activeCountForTesting(f.activity))
                f.activity.startWorktreeFlowForTest()
                assertFalse(old.isShowing); assertEquals("", input.text.toString())
                assertEquals(1, WorktreeUiLease.activeCountForTesting(f.activity))
                (ShadowDialog.getLatestDialog() as CollieBottomSheetDialog).dismiss()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, WorktreeUiLease.activeCountForTesting(f.activity))
                assertEquals(0, f.plans); assertEquals(0, f.creates[0]); assertEquals(0, f.removals[0])
            }
            assertTrue(f.controller.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
            f.activity.startWorktreeFlowForTest()
            assertEquals(1, WorktreeUiLease.activeCountForTesting(f.activity))
            f.controller.pause().stop()
            assertEquals(0, WorktreeUiLease.activeCountForTesting(f.activity))
        }
    }

    @Test fun retainedActualOpenGestureIsConsumedOnceAndFreshReviewCanOpenAgain(): Unit = runBlocking {
        withMain { f ->
            awaitCurrentRoot(f)
            val actor = f.repository.readContext()!!
            var opens = 0
            f.activity.worktreeOpener = { _, _, _ -> opens++; ApiResult.Failure(ApiFailure.Network("controlled uncertain open")) }
            val method = DashboardActivity::class.java.declaredMethods.single { it.name == "confirmOpenWorktree" }.apply { isAccessible = true }
            val root = (DashboardActivity::class.java.getDeclaredField("latestShellState").apply { isAccessible = true }.get(f.activity) as MainUiState).snapshot!!.workspaces.single { it.workspaceId == "root" }
            val worktree = Worktree(path = "/repo/topic", branch = "topic", openWorkspaceId = null, linked = true, prunable = false)
            fun review(): android.widget.TextView {
                val lease = WorktreeUiLease(f.activity, f.repository, actor)
                method.invoke(f.activity, root, worktree, Scope(), lease)
                val dialog = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
                return texts(dialog.window!!.decorView).single { it.text.toString() == f.activity.getString(R.string.action_open) }
            }
            val first = review()
            val listener = org.robolectric.shadows.ShadowView::class.java.getMethod("getOnClickListener").invoke(shadowOf(first)) as View.OnClickListener
            listener.onClick(first)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, opens)
            listener.onClick(first)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, opens)
            assertEquals(0, WorktreeUiLease.activeCountForTesting(f.activity))
            review().performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, opens)
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun confirmedNewWorktreeDispatchesOnceAndRetainsLostReplyForRecovery(): Unit = runBlocking {
        withMain { f ->
            val screen = newFormScreen(f)
            try {
                screen.input("cwd").setText("/repo")
                screen.toggle.performClick()
                screen.input("worktreeBranch").setText("review-topic")
                screen.launch.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, f.creates[0])
                val review = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                review.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, f.creates[0])
                val saved = screen.repository.unresolvedLaunchIntents(Scope()).single()
                assertEquals("worktree.createAt", saved.intent.operation)
                assertEquals(com.lateapex.collie.data.LaunchIntentState.unknown, saved.state)
                assertTrue(saved.intent.canonicalBody.contains("review-topic"))
                screen.close()
                val restored = newFormScreen(f)
                try {
                    assertEquals(1, f.creates[0])
                    assertTrue(texts(restored.activity.window.decorView).any {
                        it.text.toString() == restored.activity.getString(R.string.new_retry_same_intent)
                    })
                    assertFalse(restored.launch.isEnabled)
                } finally { restored.close() }
            } finally { screen.close() }
        }
    }

    @Test fun actualNewInvalidAndCancelledReviewsReleaseLeaseWhileCurrentTypedFormRemainsUsable(): Unit = runBlocking {
        withMain { f ->
            val controller = Robolectric.buildActivity(NewActivity::class.java, f.owner.envelope(NavigationTarget(NavigationTargetKind.NEW_LAUNCH)).putOn(NewActivity.intent(f.app, Scope())))
            val activity = controller.get()
            controller.create().start().resume(); shadowOf(Looper.getMainLooper()).idle()
            fun input(name: String) = NewActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as EditText
            val launch = NewActivity::class.java.getDeclaredField("launchButton").apply { isAccessible = true }.get(activity) as com.google.android.material.button.MaterialButton
            val toggle = NewActivity::class.java.getDeclaredField("worktreeToggle").apply { isAccessible = true }.get(activity) as com.google.android.material.switchmaterial.SwitchMaterial
            try {
                input("cwd").setText("/repo"); toggle.isChecked = true
                repeat(16) {
                    input("worktreeBranch").setText("")
                    launch.performClick(); shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(0, WorktreeUiLease.activeCountForTesting(activity))
                    assertEquals("/repo", input("cwd").text.toString())
                }
                val plans = f.plans
                repeat(16) {
                    input("worktreeBranch").setText("current-$it")
                    launch.performClick(); shadowOf(Looper.getMainLooper()).idle()
                    val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                    assertTrue(dialog.isShowing); assertEquals(1, WorktreeUiLease.activeCountForTesting(activity))
                    dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).performClick()
                    shadowOf(Looper.getMainLooper()).idle()
                    assertFalse(dialog.isShowing); assertEquals(0, WorktreeUiLease.activeCountForTesting(activity))
                    assertEquals("/repo", input("cwd").text.toString()); assertEquals(0, f.creates[0])
                }
                assertEquals(plans + 16, f.plans)
                input("worktreeBranch").setText("fresh-current")
                launch.performClick(); shadowOf(Looper.getMainLooper()).idle()
                assertTrue(ShadowDialog.getLatestDialog().isShowing)
                controller.pause().stop()
                assertEquals(0, WorktreeUiLease.activeCountForTesting(activity))
                assertEquals("", input("worktreeBranch").text.toString())
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun retainedCancelledInvalidAndRefusedNewFormsRetireWithTheirSavedCopiesAfterActualDisconnectOrPairRefusal(): Unit = runBlocking {
        for (mode in listOf("cancelled", "invalid", "refused")) for (pairing in listOf(false, true)) withMain { f ->
            f.plain.refusedPlan = mode == "refused"
            val screen = newFormScreen(f)
            val repo = screen.repository
            try {
                screen.input("cwd").setText(if (mode == "invalid") "" else "/repo")
                screen.input("worktreeBranch").setText("private-original-topic")
                screen.toggle.isChecked = true
                assertTrue(screen.launch.isEnabled); screen.launch.performClick(); shadowOf(Looper.getMainLooper()).idle()
                if (mode == "cancelled") {
                    val review = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                    assertTrue(review.isShowing); review.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).performClick(); shadowOf(Looper.getMainLooper()).idle()
                    assertFalse(review.isShowing)
                }
                assertEquals(0, WorktreeUiLease.activeCountForTesting(screen.activity))
                screen.input("cwd").setText("/private-original-folder")
                screen.input("worktreeBaseRef").setText("private-original-ref")
                screen.input("worktreeParent").setText("/private-original-parent")
                val saved = android.os.Bundle(); screen.controller.saveInstanceState(saved)
                assertEquals("/private-original-folder", saved.getString("new.cwd"))
                val originalActor = repo.readContext(Scope(), "p")!!
                val pool = Executors.newSingleThreadExecutor()
                try {
                    val retired = pool.submit {
                        if (pairing) { f.plain.pairExpired = true; runBlocking { assertTrue(repo.readPane(PaneAddress(paneId = "p"), expectedContext = originalActor) is ApiResult.Failure) } }
                        else runBlocking { assertTrue(repo.disconnect(originalActor)) }
                    }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!retired.isDone && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
                    retired.get(1, TimeUnit.SECONDS)
                } finally { pool.shutdownNow() }
                for (name in listOf("cwd", "worktreeBranch", "worktreeBaseRef", "worktreeParent")) assertEquals("", screen.input(name).text.toString())
                for (key in listOf("new.cwd", "new.worktreeBranch", "new.worktreeBase", "new.worktreeParent")) assertEquals("", saved.getString(key).orEmpty())
                assertFalse(saved.getBoolean("new.folderSelected")); assertNull(saved.getString("new.formOwner"))
                screen.launch.performClick(); shadowOf(Looper.getMainLooper()).idle(); assertEquals(0, f.creates[0])
                assertTrue(f.app.container.launchIntentStore.all(f.launchRoute).isEmpty())
            } finally { screen.controller.pause().stop().destroy() }
        }
    }

    @Test fun currentCancelledFormRotationPreservesManualInputsButReplacementCannotAdoptTheSameSavedStrings(): Unit = runBlocking {
        withMain { f ->
            var screen = newFormScreen(f)
            var saved = android.os.Bundle()
            try {
                screen.input("cwd").setText("/repo"); screen.input("worktreeBranch").setText("current-topic"); screen.toggle.isChecked = true
                screen.launch.performClick(); shadowOf(Looper.getMainLooper()).idle()
                (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                screen.input("worktreeBaseRef").setText("current-ref"); screen.input("worktreeParent").setText("/current-parent")
                screen.controller.saveInstanceState(saved)
                assertNotNull(saved.getString("new.formOwner")); assertNotNull(saved.getString("new.formIncarnation"))
                assertEquals("/repo", saved.getString("new.cwd"))
                assertEquals("current-topic", saved.getString("new.worktreeBranch"))
                assertFalse(saved.toString().contains(f.connection.token!!))
                saved = frameworkStateCopy(saved)
                screen.close()
                assertEquals("The framework-owned original saved copy survives old screen destruction", "/repo", saved.getString("new.cwd"))
                assertEquals(f.owner.serverId.value, saved.getString("new.formServerId"))
                assertEquals(f.owner.credentialIncarnation, saved.getString("new.formIncarnation"))
                val expectedSavedOwner = saved.getString("new.formOwner")
                screen = newFormScreen(f, saved = saved)
                val restoredActor = requireNotNull(screen.repository.readContext(Scope()))
                val restoredScope = NewActivity::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(screen.activity) as Scope
                val restoredCopy = NewActivity::class.java.getDeclaredField("editableFormContext").apply { isAccessible = true }.get(screen.activity) as? ScopedReadContext
                assertEquals("Restoration must retain the same original owner digest", expectedSavedOwner, restoredActor.custodyOwner.storageIdentity)
                assertEquals("Restoration must adopt only the original scope", Scope(), restoredScope)
                assertTrue("Original local copy remains current after restored inventory/catalog", restoredCopy?.let(screen.repository::isCurrent) == true)
                assertEquals("/repo", screen.input("cwd").text.toString()); assertEquals("current-topic", screen.input("worktreeBranch").text.toString())
                assertEquals("current-ref", screen.input("worktreeBaseRef").text.toString()); assertEquals("/current-parent", screen.input("worktreeParent").text.toString())
                assertEquals(0, WorktreeUiLease.activeCountForTesting(screen.activity)); assertEquals(0, f.creates[0])
                var successorSaved = android.os.Bundle(); screen.controller.saveInstanceState(successorSaved)
                successorSaved = frameworkStateCopy(successorSaved)
                screen.close()
                assertEquals("The independent framework copy must still contain the original manual cwd before replacement", "/repo", successorSaved.getString("new.cwd"))
                assertEquals("current-topic", successorSaved.getString("new.worktreeBranch"))
                val successorConnection = Connection(f.connection.origin, "replacement", "replacement-form-token")
                val (successor, result) = f.successor(successorConnection)
                val exact = (result.mutation as RegistryMutationResult.Committed).capture.find(f.owner.serverId)!!
                assertSame(successorConnection, exact.connection)
                joinAuthorityFrontier(f)
                screen = newFormScreen(f, saved = successorSaved)
                assertTrue("Restored original owner refuses replacement", texts(screen.activity.window.decorView)
                    .any { it.text.toString().contains("destination is unavailable") })
                for (key in listOf("new.cwd", "new.worktreeBranch", "new.worktreeBase", "new.worktreeParent"))
                    assertEquals("", successorSaved.getString(key).orEmpty())
                assertEquals(0, f.creates[0]); screen.close()
                screen = newFormScreen(f, successor)
                screen.input("cwd").setText("/fresh-repository"); screen.input("worktreeBranch").setText("fresh-topic")
                assertEquals("/fresh-repository", screen.input("cwd").text.toString())
                assertEquals(successor.credentialIncarnation, screen.repository.readContext()!!.connectionIncarnation)
                assertEquals(exact.credentialRevision, f.projection.captureServerCommitted().credentialRevision)
            } finally { screen.close() }
        }
    }

    @Test fun delayedOriginalRetirementAfterCancelledReviewPreservesAdmittedSuccessorEditableForm(): Unit = runBlocking {
        withMain { f ->
            val old = newFormScreen(f)
            val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
            val blocker = old.repository.onReadContextInvalidated { reason ->
                if (reason == AuthorityInvalidation.CONNECTION_CHANGED) { entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)) }
            }
            val pool = Executors.newSingleThreadExecutor()
            var fresh: NewFormScreen? = null
            try {
                old.input("cwd").setText("/repo"); old.input("worktreeBranch").setText("original-topic"); old.toggle.isChecked = true
                old.launch.performClick(); shadowOf(Looper.getMainLooper()).idle()
                (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog).getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle(); assertEquals(0, WorktreeUiLease.activeCountForTesting(old.activity))
                val (successor, result) = f.successor(Connection(f.connection.origin, "successor", "successor-retained-form-token"), interrupted = true)
                val delivery = pool.submit { f.app.container.serverRemovalCoordinator.retry(result.retirement!!.operationId) }
                awaitLatchOnMain(entered)
                val bScreen = newFormScreen(f, successor).also { fresh = it }
                val current = bScreen.repository.readContext()!!; assertTrue(bScreen.repository.isCurrent(current))
                bScreen.input("cwd").setText("/current-B-repository"); bScreen.input("worktreeBranch").setText("current-B-topic")
                bScreen.input("worktreeBaseRef").setText("current-B-ref"); bScreen.input("worktreeParent").setText("/current-B-parent")
                release.countDown(); awaitFutureOnMain(delivery); joinAuthorityFrontier(f)
                assertEquals("/current-B-repository", bScreen.input("cwd").text.toString()); assertEquals("current-B-topic", bScreen.input("worktreeBranch").text.toString())
                assertEquals("current-B-ref", bScreen.input("worktreeBaseRef").text.toString()); assertEquals("/current-B-parent", bScreen.input("worktreeParent").text.toString())
                assertTrue(bScreen.repository.isCurrent(current)); assertNull(old.repository.readContext()); assertEquals(0, f.creates[0])
                assertEquals("", old.input("cwd").text.toString()); assertEquals("", old.input("worktreeBranch").text.toString())
            } finally {
                release.countDown(); blocker.close(); pool.shutdownNow()
                fresh?.controller?.pause()?.stop()?.destroy(); old.controller.pause().stop().destroy()
            }
        }
    }

    private class NewFormScreen(val controller: org.robolectric.android.controller.ActivityController<NewActivity>) {
        val activity get() = controller.get()
        val repository get() = ActivityServerDestination.retain(activity, (activity.application as CollieApplication).container).repository
        fun input(name: String) = NewActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as EditText
        val launch get() = NewActivity::class.java.getDeclaredField("launchButton").apply { isAccessible = true }.get(activity) as com.google.android.material.button.MaterialButton
        val toggle get() = NewActivity::class.java.getDeclaredField("worktreeToggle").apply { isAccessible = true }.get(activity) as com.google.android.material.switchmaterial.SwitchMaterial
        fun close() {
            if (activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.DESTROYED) return
            if (activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) controller.pause()
            if (activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) controller.stop()
            controller.destroy()
        }
    }
    /** Android retains an independent parcelled state snapshot, not the live producer Bundle. */
    private fun frameworkStateCopy(original: android.os.Bundle): android.os.Bundle {
        val parcel = android.os.Parcel.obtain()
        try {
            parcel.writeBundle(original)
            parcel.setDataPosition(0)
            val loader = NewActivity::class.java.classLoader
            return requireNotNull(parcel.readBundle(loader)).apply { classLoader = loader }
        } finally { parcel.recycle() }
    }

    private fun newFormScreen(f: Fixture, owner: SavedFixtureOwner = f.owner, saved: android.os.Bundle? = null): NewFormScreen {
        // A restored entry keeps its captured address even after the credential changes.
        val intent = ServerNavigationEnvelope(owner.serverId, NavigationTarget(NavigationTargetKind.NEW_LAUNCH, Scope()),
            owner.credentialIncarnation).putOn(NewActivity.intent(f.app, Scope()))
        val controller = Robolectric.buildActivity(NewActivity::class.java, intent)
        try {
        controller.create(saved).start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        val destination = ActivityServerDestination.retain(controller.get(), f.app.container)
        if (destination.hasLane) {
            assertEquals(owner.serverId, destination.serverId)
            assertEquals(owner.credentialIncarnation, destination.credentialIncarnation)
            assertSame("New uses its actual captured production destination", destination.repository,
                NewActivity::class.java.getDeclaredField("repository").apply { isAccessible = true }.get(controller.get()))
            val screen = NewFormScreen(controller)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            fun ready(): Boolean {
                val copied = NewActivity::class.java.getDeclaredField("editableFormContext").apply { isAccessible = true }.get(screen.activity) as? ScopedReadContext
                val scoped = NewActivity::class.java.getDeclaredField("scopedSnapshotReady").apply { isAccessible = true }.getBoolean(screen.activity)
                val progress = NewActivity::class.java.getDeclaredField("progress").apply { isAccessible = true }.get(screen.activity) as View
                return copied != null && copied.committedServerId == owner.serverId &&
                    copied.connectionIncarnation == owner.credentialIncarnation && screen.repository.isCurrent(copied) &&
                    scoped && progress.visibility != View.VISIBLE
            }
            while (!ready() && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
            assertTrue("The actual created New lane must finish its original scoped form adoption", ready())
        }
        return NewFormScreen(controller)
        } catch (failure: Throwable) {
            // Construction/readiness assertions own this newly created private copy even when
            // the caller's assignment never completes. Preserve the real admission failure.
            runCatching { NewFormScreen(controller).close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun <T> awaitFutureOnMain(future: java.util.concurrent.Future<T>): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!future.isDone && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
        return try { future.get(1, TimeUnit.SECONDS) }
        catch (timeout: java.util.concurrent.TimeoutException) {
            val frontiers = Thread.getAllStackTraces().entries.filter { it.key.name.startsWith("collie-") }.take(8)
                .joinToString("; ") { (thread, frames) -> thread.name + ":" + thread.state + ":" +
                    frames.take(24).joinToString(",") { it.className + "." + it.methodName + ":" + it.lineNumber } }
            throw AssertionError("Exact original authority frontier did not ACK within the unchanged bound; $frontiers", timeout)
        }
    }

    private fun awaitLatchOnMain(latch: java.util.concurrent.CountDownLatch) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (latch.count != 0L && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
        assertEquals("Original callback reached after preceding real Main custody ACKs", 0L, latch.count)
    }

    private fun joinAuthorityFrontier(f: Fixture) {
        val worker = Executors.newSingleThreadExecutor()
        try { awaitFutureOnMain(worker.submit {
            f.app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting()
            f.projection.awaitPublicationForTesting()
        }) } finally { worker.shutdownNow() }
    }

    private suspend fun withDashboard(f: Fixture, owner: SavedFixtureOwner, action: suspend (Fixture) -> Unit) {
        val intent = owner.envelope(NavigationTarget(NavigationTargetKind.SERVER_HOME)).putOn(Intent(f.app, DashboardActivity::class.java))
        val controller = Robolectric.buildActivity(DashboardActivity::class.java, intent).create().start().resume()
        val repository = ActivityServerDestination.retain(controller.get(), f.app.container).repository
        val fresh = Fixture(f.app, owner.connection, owner, f.api, f.projection, repository, controller,
            f.counters, f.removals, f.creates, f.forcedEntered, f.forcedReply, f.plain)
        try { awaitCurrentRoot(fresh); action(fresh) } finally { controller.pause().stop().destroy() }
    }

    private suspend fun withMain(holdFolders: Boolean = false, holdLaunch: Boolean = false, multipleHosts: Boolean = false, pane: PaneSummary? = null, action: suspend (Fixture) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val connection = Connection(CollieOrigin("https://worktree-authority.fixture/"), "phone", "paired-fixture")
        val snapshot = SnapshotResponse("collie", device = DeviceAuthorization(true, "phone", true), agents = listOfNotNull(pane), shellPanes = emptyList(),
            servers = if (multipleHosts) listOf(
                ServerSummary("lead", "Lead", true, true, "ok", lastSeenAt = System.currentTimeMillis()),
                ServerSummary("peer", "Peer", false, true, "ok", lastSeenAt = System.currentTimeMillis()),
            ) else null,
            workspaces = listOf(WorkspaceSummary("root", 1, "root", false, "tab", 1, 0, repoRoot = "/repo", isWorktree = false, folder = "/repo")) +
                if (multipleHosts) listOf(WorkspaceSummary("second", 2, "second", false, "tab2", 1, 0,
                    repoRoot = "/second", isWorktree = false, folder = "/second")) else emptyList(),
            tabs = emptyList(), ts = 1)
        val counters = IntArray(4)
        val plain = PlainSpaceControl(holdFolders, holdLaunch)
        val removals = IntArray(1)
        val creates = IntArray(1)
        val forcedEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val forcedReply = kotlinx.coroutines.CompletableDeferred<WorktreeRemovePlanResponse>()
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<SnapshotResponse> {
                counters[3]++
                val current = if (plain.snapshotAuthorized) snapshot else snapshot.copy(device = DeviceAuthorization(true, "phone", false))
                return ApiResult.Success(current, 200)
            }
            // Main starts with an explicit refresh before its accepted snapshot. Delegating
            // that call to the real client would contact this deliberately non-routable origin
            // and freeze authority independently of the lifecycle scenario under test.
            override suspend fun refresh(connection: Connection, scope: Scope): ApiResult<ActionResponse> { counters[2]++; return ApiResult.Success(ActionResponse(true), 200) }
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(receiptContextBound = true, control = ControlCapabilityResponse(mapOf("worktreeRemove" to true)), mux = MuxConfigResponse(capabilities = mapOf("removeWorktree" to true, "createSpace" to true, "createWorktree" to true))), 200)
            override suspend fun launchers(connection: Connection, scope: Scope) = ApiResult.Success(LaunchersResponse(emptyList(), "/home/op", items = listOf(LauncherItem("agent:codex", StartTarget(harness = "codex"), "agents", "Codex", "harness", false, true, true, harness = "codex"))), 200)
            override suspend fun folders(connection: Connection, scope: Scope): ApiResult<FoldersResponse> {
                plain.folderCalls++
                val response = if (plain.holdFolders) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { plain.folderReply.await() }
                    else FoldersResponse(recent = listOf("/original-recent"), favourites = emptyList(), home = "/home/op")
                return ApiResult.Success(response, 200)
            }
            override suspend fun starFolder(connection: Connection, scope: Scope, folder: String, starred: Boolean): ApiResult<FoldersResponse> {
                plain.stars++
                plain.starFailure?.let { return ApiResult.Failure(it) }
                return ApiResult.Success(FoldersResponse(listOf(folder), emptyList(), "/home/op"), 200)
            }
            override suspend fun createWorkspace(connection: Connection, scope: Scope, label: String?, cwd: String?): ApiResult<CreateResponse> {
                plain.creates++; plain.createdCwd = cwd
                return ApiResult.Success(CreateResponse(ok = false, error = "fixture deliberately remains on Main"), 200)
            }
            override suspend fun startLaunchFrozen(connection: Connection, scope: Scope, canonicalBody: String): ApiResult<CreateResponse> {
                plain.launches++
                plain.launchEntered.complete(Unit)
                return if (plain.holdLaunch) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { plain.launchReply.await() }
                    else ApiResult.Failure(ApiFailure.Network("fixture deliberate unknown outcome"))
            }
            override suspend fun launch(connection: Connection, scope: Scope, command: String, besidePaneId: String?): ApiResult<CreateResponse> {
                plain.launches++
                return ApiResult.Failure(ApiFailure.Network("fixture legacy outcome"))
            }
            override suspend fun planWorktreeRemoval(connection: Connection, scope: Scope, workspaceId: String, force: Boolean): ApiResult<WorktreeRemovePlanResponse> {
                if (!force) return ApiResult.Failure(ApiFailure.Http(409, "Review force separately", "worktree.dirty_worktree_requires_force"))
                forcedEntered.complete(Unit)
                return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { ApiResult.Success(forcedReply.await(), 200) }
            }
            override suspend fun removeWorktree(connection: Connection, scope: Scope, workspaceId: String, request: WorktreeRemoveRequest): ApiResult<WorktreeRemoveResponse> { removals[0]++; return ApiResult.Failure(ApiFailure.Network("not dispatched by this fixture")) }
            override suspend fun listWorktrees(connection: Connection, scope: Scope, workspaceId: String): ApiResult<WorktreeListResponse> { counters[0]++; return ApiResult.Success(WorktreeListResponse(true), 200) }
            override suspend fun planWorktree(connection: Connection, scope: Scope, cwd: String, branch: String?, parent: String?): ApiResult<WorktreePlanResponse> { counters[1]++; return ApiResult.Success(WorktreePlanResponse(true, repoRoot = "/repo", defaultBranch = "main", branchValid = !plain.refusedPlan, defaultTarget = WorktreeDefaultTarget("/repo-" + branch, false)), 200) }
            override suspend fun pane(connection: Connection, address: PaneAddress, lines: Int, etag: String?, markSeen: Boolean): ApiResult<PaneReadResponse> =
                if (plain.pairExpired) ApiResult.Failure(ApiFailure.Http(401, "controlled authoritative refusal", "pairing.expired", source = FailureSource.COLLIE, factor = FailureFactor.PAIRING))
                else ApiResult.Success(PaneReadResponse(address.paneId, "fixture pane", false, 1), 200)
            override suspend fun createWorktreeAtFrozen(connection: Connection, scope: Scope, canonicalBody: String): ApiResult<WorktreeOpenResponse> { creates[0]++; return ApiResult.Failure(ApiFailure.Network("fixture dispatch must remain deliberate")) }
        }
        val owner = LegacyFixtureDependencies.captureOwner(app.container, connection, api)
        val projection = RegistryServerConnectionStore(app.container.serverRegistry, owner.serverId)
        val intent = owner.envelope(NavigationTarget(NavigationTargetKind.SERVER_HOME)).putOn(Intent(app, DashboardActivity::class.java))
        val controller = Robolectric.buildActivity(DashboardActivity::class.java, intent)
        assertSame("The Activity uses this sandbox's actual Application", app, controller.get().application)
        controller.create().start().resume()
        val repository = ActivityServerDestination.retain(controller.get(), app.container).repository
        val model = DashboardActivity::class.java.getDeclaredField("viewModel").apply { isAccessible = true }.get(controller.get()) as MainViewModel
        val fixture = Fixture(app, connection, owner, api, projection, repository, controller, counters, removals, creates, forcedEntered, forcedReply, plain)
        var primaryFailure: Throwable? = null
        try {
            assertSame(app, model.getApplication<CollieApplication>())
            assertSame(repository, MainViewModel::class.java.getDeclaredField("repository").apply { isAccessible = true }.get(model))
            awaitCurrentRoot(fixture)
            assertTrue("Actual Main startup refresh reaches the supported API", counters[2] > 0)
            assertTrue("Actual Main snapshot reaches the supported API", counters[3] > 0)
            action(fixture)
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            val cleanupFailures = mutableListOf<Throwable>()
            fun cleanup(action: () -> Unit) { runCatching(action).exceptionOrNull()?.let(cleanupFailures::add) }
            plain.folderReply.complete(FoldersResponse(emptyList(), emptyList(), "/home/op"))
            plain.launchReply.complete(ApiResult.Failure(ApiFailure.Network("fixture released at teardown")))
            forcedReply.cancel()
            cleanup { controller.pause().stop().destroy() }
            // Retire only this fixture's explicitly captured rows; no selected-owner cleanup.
            cleanup { fixture.owners.asReversed().forEach { captured ->
                // A successful actor-qualified disconnect/authoritative refusal can leave only
                // the same ID's inert metadata at exactly the next credential revision.
                val row = app.container.serverRegistry.find(captured.serverId)
                if (row != null && row.activeConnection == null && row.credentialIncarnationId == null &&
                    row.credentialRevision == captured.credentialRevision + 1 && row.normalizedBaseUrl == captured.connection.origin)
                    app.container.serverRemovalCoordinator.remove(row)
                else runCatching { captured.remove() }
            } }
            cleanup { joinAuthorityFrontier(fixture) }
            cleanup { projection.close() }
            cleanupFailures.firstOrNull()?.let { cleanupFailure ->
                cleanupFailures.drop(1).forEach(cleanupFailure::addSuppressed)
                primaryFailure?.addSuppressed(cleanupFailure) ?: throw cleanupFailure
            }
        }
    }

    private fun awaitCurrentRoot(fixture: Fixture, advanceOnePollMs: Long? = null) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var pollOpportunity = advanceOnePollMs
        do {
            shadowOf(Looper.getMainLooper()).idle()
            pollOpportunity?.let { milliseconds ->
                // Execute the production Handler/coroutine tick, rather than refreshing manually
                // or advancing virtual time repeatedly until some authority happens to appear.
                pollOpportunity = null
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(milliseconds))
            }
            val state = DashboardActivity::class.java.getDeclaredField("latestShellState").apply { isAccessible = true }.get(fixture.activity) as MainUiState
            if (fixture.repository.writesAllowed() && state.writeAuthorized &&
                state.originalReadContext?.let(fixture.repository::isCurrent) == true &&
                state.snapshot?.workspaces?.any { it.repoRoot != null && it.isWorktree == false } == true) return
            Thread.yield()
        } while (System.nanoTime() < deadline)
        val state = DashboardActivity::class.java.getDeclaredField("latestShellState").apply { isAccessible = true }.get(fixture.activity) as MainUiState
        val failure = fixture.repository.accessFailure
        throw AssertionError("Current repository snapshot supplies the real worktree form before the unchanged five-second bound; " +
            "refreshCalls=${fixture.counters[2]}, snapshotCalls=${fixture.counters[3]}, " +
            "writes=${fixture.repository.writesAllowed()}, stateWrite=${state.writeAuthorized}, " +
            "actorCurrent=${state.originalReadContext?.let(fixture.repository::isCurrent)}, " +
            "workspaces=${state.snapshot?.workspaces?.size}, failureType=${failure?.javaClass?.simpleName}")
    }

    private class PlainSpaceControl(val holdFolders: Boolean, val holdLaunch: Boolean) {
        val launchEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val launchReply = kotlinx.coroutines.CompletableDeferred<ApiResult<CreateResponse>>()
        val folderReply = kotlinx.coroutines.CompletableDeferred<FoldersResponse>()
        var folderCalls = 0
        var stars = 0
        var starFailure: ApiFailure? = null
        var creates = 0
        var createdCwd: String? = null
        var launches = 0
        var snapshotAuthorized = true
        var refusedPlan = false
        var pairExpired = false
    }

    private class Fixture(val app: CollieApplication, val connection: Connection, val owner: SavedFixtureOwner, val api: CollieApi,
        val projection: RegistryServerConnectionStore, val repository: CollieRepository,
        val controller: org.robolectric.android.controller.ActivityController<DashboardActivity>, val counters: IntArray, val removals: IntArray, val creates: IntArray,
        val forcedEntered: kotlinx.coroutines.CompletableDeferred<Unit>, val forcedReply: kotlinx.coroutines.CompletableDeferred<WorktreeRemovePlanResponse>, val plain: PlainSpaceControl) {
        // Freeze the local custody route from this actual lane at fixture entry. Async
        // completion and stopped/retired assertions never sample a replacement actor.
        val launchRoute = requireNotNull(repository.readContext(Scope())?.savedServerCustodyRoute()).also {
            check(it.serverId == owner.serverId && it.credentialIncarnation == owner.credentialIncarnation)
        }
        val activity get() = controller.get()
        val lists get() = counters[0]
        val plans get() = counters[1]
        val owners = mutableListOf(owner)
        fun captureSuccessor(result: SavedCredentialReplacementResult, replacement: Connection): SavedFixtureOwner =
            LegacyFixtureDependencies.captureCommittedSuccessor(app.container, owner, result, replacement, api).also { owners += it }
        fun successor(replacement: Connection, interrupted: Boolean = false): Pair<SavedFixtureOwner, SavedCredentialReplacementResult> {
            if (interrupted) app.container.serverRemovalCoordinator.beforeCleanupForTesting = { step ->
                if (step == "original-admission") error("Controlled interruption after durable replacement")
            }
            val result = try { owner.replaceCredential(replacement) }
                finally { app.container.serverRemovalCoordinator.beforeCleanupForTesting = {} }
            val successor = captureSuccessor(result, replacement)
            return successor to result
        }
    }
    private fun texts(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }
}
