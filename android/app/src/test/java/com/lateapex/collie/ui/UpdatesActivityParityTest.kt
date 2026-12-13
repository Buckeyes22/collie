package com.lateapex.collie.ui

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController

@RunWith(RobolectricTestRunner::class)
class UpdatesActivityParityTest {
    private val application = ApplicationProvider.getApplicationContext<CollieApplication>()
    private lateinit var legacyActivityFixture: LegacyActivityFixture
    private lateinit var owner: SavedFixtureOwner
    private val dismissals = mutableListOf<Pair<String, UpdateDismissalScope>>()
    private val responseApi = object : CollieApi by UnavailableFixtureApi {
        override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(
            SnapshotResponse("connected", device = DeviceAuthorization(true, "phone", true),
                agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
        // All parity cases render a specific state. Background polling must neither supply
        // an earlier default presentation nor invalidate the approved snapshot.
        override suspend fun updateState(connection: Connection) = ApiResult.NotModified(null)
        override suspend fun dismissUpdate(connection: Connection, version: String, scope: UpdateDismissalScope): ApiResult<UpdateInfo> {
            dismissals += version to scope
            return ApiResult.Failure(ApiFailure.Network("Offline"))
        }
    }
    private val activityCleanup = mutableListOf<() -> Unit>()

    @Before
    fun installControlledDestinationFixture() {
        assertTrue("Ready fixture starts without saved servers", application.container.serverRegistry.capture().records.isEmpty())
        legacyActivityFixture = LegacyActivityFixture(application)
        owner = LegacyFixtureDependencies.captureOwner(application.container,
            com.lateapex.collie.domain.Connection(com.lateapex.collie.domain.CollieOrigin("https://updates-parity.fixture.invalid/"),
                "Updates parity", "fixture-token"), responseApi)
    }

    @After
    fun releaseControlledDestinationFixture() {
        activityCleanup.asReversed().forEach { runCatching { it() } }
        activityCleanup.clear()
        legacyActivityFixture.close()
    }

    private fun <T : Activity> start(controller: ActivityController<T>): ActivityController<T> {
        activityCleanup += { controller.destroy() }
        owner.envelope(NavigationTarget(NavigationTargetKind.UPDATES)).putOn(controller.get().intent)
        return controller.create().start().resume()
    }

    @Test
    fun confirmationReplacesActionsInsideTheCardAndRequiresASecondTap() {
        val activity = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()
        var started = false

        activity.showConfirmation(
            "Update to 1.6.0?",
            "Your terminal session stays alive. The phone view drops for up to 30 seconds.",
            "Yes, update",
        ) { started = true }

        assertFalse(started)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updates_native_standard_actions).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_native_confirmation).visibility)
        assertEquals(
            "Update to 1.6.0?",
            activity.findViewById<TextView>(R.id.updates_native_confirmation_title).text,
        )
        assertEquals(
            "Updates parity · https://updates-parity.fixture.invalid/\nYour terminal session stays alive. The phone view drops for up to 30 seconds.",
            activity.findViewById<TextView>(R.id.updates_native_confirmation_body).text,
        )

        listOf(R.id.updates_start_button, R.id.updates_native_offer_dismiss_button,
            R.id.updates_snooze_button, R.id.updates_native_confirmation_confirm,
            R.id.updates_native_confirmation_cancel).forEach { id ->
            val button = activity.findViewById<View>(id)
            assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, button.layoutParams.height)
            assertTrue(button.minimumHeight >= activity.resources.getDimensionPixelSize(R.dimen.collie_touch_target))
        }
        activity.findViewById<View>(R.id.updates_native_confirmation_confirm).performClick()
        assertTrue(started)
        assertFalse(activity.findViewById<View>(R.id.updates_native_confirmation_confirm).isEnabled)
        assertFalse(activity.findViewById<View>(R.id.updates_native_confirmation_cancel).isEnabled)
        assertEquals(
            "Starting…",
            activity.findViewById<TextView>(R.id.updates_native_confirmation_confirm).text,
        )
    }

    @Test
    fun cancelLeavesTheUpdateUntouchedAndRestoresTheActionArea() {
        val activity = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()
        var started = false
        activity.showConfirmation("Retry the crew update?", "Only peers run.", "Yes, retry") {
            started = true
        }

        activity.findViewById<View>(R.id.updates_native_confirmation_cancel).performClick()

        assertFalse(started)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_native_standard_actions).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updates_native_confirmation).visibility)
    }

    @Test
    fun cardSaysReleasesBehindNotAVersionList() {
        val activity = launchUpdates(
            running = "1.5.1",
            latest = "1.8.0",
            newer = listOf("1.5.2", "1.5.3", "1.5.4", "1.5.5", "1.5.6", "1.6.0", "1.7.0", "1.8.0"),
        )
        val summary = activity.findViewById<TextView>(R.id.updates_native_summary).text.toString()
        assertTrue(summary.contains("8 releases behind"))
        assertFalse(summary.contains("1.5.2"))
    }

    @Test
    fun remindIsAButtonAndBlockedReasonIsOneLine() {
        val activity = launchUpdates(preflightRed = 3)
        assertTrue(activity.findViewById<View>(R.id.updates_snooze_button) is com.google.android.material.button.MaterialButton)
        assertEquals("Remind me next digest", activity.findViewById<TextView>(R.id.updates_snooze_button).text.toString())
        assertEquals(
            "Blocked by 3 preflight checks",
            activity.findViewById<TextView>(R.id.updates_native_blocked_reason).text.toString(),
        )
    }

    @Test
    fun dismissalAcknowledgementIsServerBackedVersionAndScopeSpecific() {
        val activity = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()
        activity.renderForTest(updateState(latest = "1.8.0", dismissedOffer = "1.8.0", dismissedCrew = "1.8.0"))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updates_native_offer_dismiss_button).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_snooze_button).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.updates_native_error).text.contains("Offer for 1.8.0"))

        // A new version is a new notice, even when this activity/client restored an old acknowledgement.
        activity.renderForTest(updateState(latest = "1.9.0", dismissedOffer = "1.8.0", dismissedCrew = "1.8.0"))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_native_offer_dismiss_button).visibility)
        assertEquals("Hide offer for 1.9.0", activity.findViewById<TextView>(R.id.updates_native_offer_dismiss_button).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updates_native_crew_dismiss_button).visibility)

        activity.renderForTest(updateState(major = "2.0.0", dismissedOffer = "1.9.0"))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_native_offer_dismiss_button).visibility)
        assertEquals("Hide offer for 2.0.0", activity.findViewById<TextView>(R.id.updates_native_offer_dismiss_button).text.toString())
    }

    @Test
    fun crewDismissalIsIndependentAndOnlyForSettledFailedCrewNotice() {
        val activity = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()
        activity.renderForTest(updateState(crewTarget = "1.8.0", dismissedCrew = "1.8.0"))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updates_native_crew_dismiss_button).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.updates_native_error).text.contains("Crew notice for 1.8.0"))

        activity.renderForTest(updateState(crewTarget = "1.8.0", dismissedCrew = null))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_native_crew_dismiss_button).visibility)
        assertEquals("Hide crew notice for 1.8.0", activity.findViewById<TextView>(R.id.updates_native_crew_dismiss_button).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updates_native_offer_dismiss_button).visibility)

        activity.renderForTest(updateState(crewTarget = "1.8.0", runState = "staging", dismissedCrew = null))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updates_native_crew_dismiss_button).visibility)
    }

    @Test
    fun offerAndCrewAcknowledgementsNeverHideTheOtherScope() {
        val activity = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()
        activity.renderForTest(updateState(latest = "1.8.0", crewTarget = "1.8.0", dismissedOffer = "1.8.0"))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updates_native_offer_dismiss_button).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_native_crew_dismiss_button).visibility)

        activity.renderForTest(updateState(latest = "1.8.0", crewTarget = "1.8.0", dismissedCrew = "1.8.0"))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_native_offer_dismiss_button).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updates_native_crew_dismiss_button).visibility)
    }

    @Test
    fun digestReminderDoesNotLocallyDismissTheOffer() {
        val activity = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()
        activity.renderForTest(updateState(latest = "1.8.0"))
        activity.findViewById<View>(R.id.updates_snooze_button).performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_native_offer_dismiss_button).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_snooze_button).visibility)
    }

    @Test
    fun refusalRetainsNoticeAndOnlyExactServerAcknowledgementHidesIt() {
        val activity = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()
        val current = updateState(latest = "1.8.0")
        val refused = UpdateNativePresentation.reconcileDismissal(
            current,
            "1.8.0",
            com.lateapex.collie.network.UpdateDismissalScope.OFFER,
            com.lateapex.collie.network.ApiResult.Failure(
                com.lateapex.collie.network.ApiFailure.Http(400, "bad version", null),
            ),
        )
        assertTrue(refused.failed)
        assertFalse(refused.acknowledged)
        assertEquals(current, refused.state)
        activity.renderForTest(refused.state)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_native_offer_dismiss_button).visibility)

        val confirmed = UpdateNativePresentation.reconcileDismissal(
            current,
            "1.8.0",
            com.lateapex.collie.network.UpdateDismissalScope.OFFER,
            com.lateapex.collie.network.ApiResult.Success(
                com.lateapex.collie.network.UpdateInfo(
                    current = "1.7.0", latest = "1.8.0", latestUrl = null, releaseAvailable = true,
                    majorAvailable = null, majorUrl = null, bridgeStale = false, checkedAt = 1,
                    dismissedVersion = "1.8.0",
                ),
                200,
            ),
        )
        assertTrue(confirmed.acknowledged)
        activity.renderForTest(confirmed.state)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updates_native_offer_dismiss_button).visibility)
    }

    @Test fun preflightExpandsAndCollapsesAndMajorUpdateRequiresReview() {
        val activity = launchUpdates(latest = "1.8.0", preflightRed = 1)
        val toggle = activity.findViewById<View>(R.id.updates_native_preflight_toggle)
        val body = (toggle.parent as ViewGroup).getChildAt(1)
        val initial = toggle.contentDescription
        assertEquals(View.VISIBLE, body.visibility)
        assertTrue(toggle.performClick())
        assertEquals(View.GONE, body.visibility)
        assertTrue(initial != toggle.contentDescription)
        assertTrue(toggle.performClick())
        assertEquals(View.VISIBLE, body.visibility)
        assertTrue((body as ViewGroup).childCount > 0)
        assertEquals(initial, toggle.contentDescription)
        org.robolectric.Shadows.shadowOf(activity.mainLooper).idle()
        activity.renderForTest(updateState(major = "2.0.0").copy(preflight = PreflightReport(1, "green", emptyList())))
        val major = activity.findViewById<View>(R.id.updates_native_major_button)
        assertTrue(major.isEnabled)
        assertTrue(major.performClick())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_native_confirmation).visibility)
        assertEquals(activity.getString(R.string.updates_native_major_confirm_title, "2.0.0"),
            activity.findViewById<TextView>(R.id.updates_native_confirmation_title).text.toString())
        assertTrue(activity.findViewById<View>(R.id.updates_native_confirmation_cancel).performClick())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.updates_native_standard_actions).visibility)
    }

    @Test fun interruptedRunRevealsItsLogOnDemandAndRetriesTheOriginalTarget() {
        val activity = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()
        org.robolectric.Shadows.shadowOf(activity.mainLooper).idle()
        val state = updateState(latest = "1.9.0", runState = "interrupted")
        activity.renderForTest(state.copy(run = requireNotNull(state.run).copy(to = "1.8.0", logTail = "Interrupted step")))
        fun toggle() = activity.findViewById<View>(R.id.updates_native_log_toggle)
        fun log() = activity.findViewById<ViewGroup>(R.id.updates_native_log_tail)
        assertEquals(null, log())
        assertTrue(toggle().performClick())
        assertEquals("Interrupted step", (log().getChildAt(0) as TextView).text.toString())
        assertTrue(toggle().performClick())
        assertEquals(null, log())
        val retry = activity.findViewById<View>(R.id.updates_native_retry_button)
        assertTrue(retry.isEnabled)
        assertTrue(retry.performClick())
        assertEquals(activity.getString(R.string.updates_native_confirm_title, "1.8.0"),
            activity.findViewById<TextView>(R.id.updates_native_confirmation_title).text.toString())
        assertTrue(activity.findViewById<View>(R.id.updates_native_confirmation_cancel).performClick())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updates_native_confirmation).visibility)
    }

    @Test fun noticeButtonsDispatchTheExactScopeAndRemainAvailableAfterFailure() {
        val activity = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()
        for ((id, scope) in listOf(R.id.updates_native_offer_dismiss_button to UpdateDismissalScope.OFFER,
            R.id.updates_native_crew_dismiss_button to UpdateDismissalScope.CREW)) {
            val version = if (scope == UpdateDismissalScope.OFFER) "1.8.0" else "1.9.0"
            activity.renderForTest(if (scope == UpdateDismissalScope.OFFER) updateState(latest = version) else updateState(crewTarget = version))
            val button = activity.findViewById<View>(id)
            assertEquals(View.VISIBLE, button.visibility)
            assertTrue(button.performClick())
            org.robolectric.Shadows.shadowOf(activity.mainLooper).idle()
            assertEquals(version to scope, dismissals.last())
            assertEquals(View.VISIBLE, button.visibility)
            assertTrue(button.isEnabled)
            assertTrue(activity.findViewById<TextView>(R.id.updates_native_error).text.contains(
                activity.getString(R.string.updates_native_dismiss_failed)))
        }
        assertEquals(2, dismissals.size)
    }

    private fun updateState(
        latest: String? = null,
        major: String? = null,
        dismissedOffer: String? = null,
        dismissedCrew: String? = null,
        crewTarget: String? = null,
        runState: String? = null,
    ) = com.lateapex.collie.network.UpdateCheckResponse(
        current = "1.7.0",
        latest = latest,
        latestUrl = null,
        releaseAvailable = latest != null,
        majorAvailable = major,
        majorUrl = null,
        peersTo = crewTarget,
        settledAt = 1L.takeIf { crewTarget != null },
        peers = listOfNotNull("peer".takeIf { crewTarget != null }?.let {
            com.lateapex.collie.network.UpdatePeerLeg(it, "stuck", version = "1.7.0")
        }),
        run = runState?.let {
            com.lateapex.collie.network.UpdateRun(
                schema = 1, state = it, from = "1.6.0", to = crewTarget, startedAt = 1, updatedAt = 2,
                pid = 1, attempt = 1,
            )
        },
        bridgeStale = false,
        checkedAt = 1,
        dismissedVersion = dismissedOffer,
        dismissedCrewVersion = dismissedCrew,
    )

    private fun launchUpdates(
        running: String = "1.5.1",
        latest: String? = null,
        newer: List<String> = emptyList(),
        preflightRed: Int = 0,
        remedy: (Int) -> String = { index -> "collie doctor --fix --step $index" },
    ): UpdatesActivity {
        val activity = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()
        val checks = (0 until preflightRed).map { index ->
            com.lateapex.collie.network.PreflightCheck(
                id = "check-$index",
                verdict = "red",
                reason = "check $index failed",
                remedy = remedy(index),
            )
        }
        activity.renderForTest(
            com.lateapex.collie.network.UpdateCheckResponse(
                current = running,
                latest = latest,
                latestUrl = null,
                releaseAvailable = latest != null && latest != running,
                majorAvailable = null,
                majorUrl = null,
                bridgeStale = false,
                checkedAt = 1,
                newerVersions = newer,
                preflight = com.lateapex.collie.network.PreflightReport(
                    schema = 1,
                    verdict = if (preflightRed > 0) "red" else "green",
                    checks = checks,
                ),
            ),
        )
        return activity
    }

    @Test
    fun remedyLinesDropMarkdownBackticks() {
        // The bridge writes remedies as markdown; shown as plain text the ticks read literally
        // ("Fix on the host: `git stash` or commit them…", S25 Ultra walk 2026-09-11).
        val activity = launchUpdates(latest = "1.8.0", newer = listOf("1.8.0"), preflightRed = 1, remedy = { "`git stash` or commit them, then re-run this check" })
        val texts = generateSequence(listOf<View>(activity.window.decorView)) { level ->
            level.filterIsInstance<ViewGroup>().flatMap { g -> (0 until g.childCount).map(g::getChildAt) }.takeIf { it.isNotEmpty() }
        }.flatten().filterIsInstance<TextView>().map { it.text.toString() }.toList()
        val line = texts.single { it.startsWith("Fix on the host:") }
        assertEquals("Fix on the host: git stash or commit them, then re-run this check", line)
    }

    @Test
    fun restartProgressAndPackActionCopyMatchesTheWebContract() {
        val resources = application.resources

        assertEquals("Back", resources.getString(R.string.updates_native_back))
        assertEquals("Update Collie", resources.getString(R.string.updates_native_card_title))
        assertEquals("Update crew to 1.6.0", resources.getString(R.string.updates_native_action_pack, "1.6.0"))
        assertEquals("Restarting. This is not an outage.", resources.getString(R.string.updates_native_state_restarting))
        assertEquals(
            "Keep this screen open. Your terminal session is untouched.",
            resources.getString(R.string.updates_native_progress_note),
        )
    }
}
