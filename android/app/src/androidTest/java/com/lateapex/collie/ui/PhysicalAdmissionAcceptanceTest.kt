package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.widget.EditText
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.lateapex.collie.BuildConfig
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.SnapshotResponse
import com.lateapex.collie.network.retiresPairing
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Existing paired HTTPS, no invented issuer or authentication headers.
 *
 * Run links first. Then run the held revocation selector with admissionWaitForParent=true.
 * At the READY marker the parent uses the NORMAL CLI against ONLY the completion stock state:
 * COLLIE_STATE_DIR=<actual stock state> HERDR_PLUGIN_CONFIG_DIR=<actual stock config>
 * HERDR_SOCKET_PATH=/var/tmp/cc13-h/herdr/sessions/cc13/herdr.sock
 * bun cli/main.ts devices revoke 'completion Pixel'
 * Never guess the state/config directories or edit/copy the registry. The marker has only the
 * public owned label, committed incarnation and process ID. Reads use the retained original
 * connection while this test is alive; it never restores a token after native retirement.
 * After success, parent kills/reopens ONLY the completion namespace and supplies admissionPriorPid
 * to the restart selector. Native pairing repair is a separate operator action after acceptance.
 * URL refusal exercises DashboardActivity's existing native deep-link boundary; this does not claim
 * a QR scanner/share importer or a configured external identity-expiry environment exists.
 */
@RunWith(AndroidJUnit4::class)
class PhysicalAdmissionAcceptanceTest {
    @get:org.junit.Rule val physicalOwnerRule = PhysicalFixturePaths.ownerRule()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private data class Live(val app: CollieApplication, val original: Connection, val owner: PhysicalFixturePaths.Owner)

    private fun live(paired: Boolean): Live {
        val supplied = args.getString("liveOrigin")
        assumeTrue("No liveOrigin supplied; physical admission acceptance is opt-in", supplied != null)
        assertFalse("Supplied liveOrigin must not be blank", supplied.isNullOrBlank())
        assertTrue("Only the isolated completion app may run this drill", BuildConfig.APPLICATION_ID.endsWith(".completiontest"))
        val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as CollieApplication
        val expected = app.container.originValidator.requireValid(ORIGIN)
        assertEquals("Only the exact task-owned stock HTTPS mount is accepted", expected, app.container.originValidator.requireValid(requireNotNull(supplied)))
        assertEquals("Only the disposable stock shell is accepted", PANE, args.getString("livePaneId"))
        assertTrue("Keep this drill on the local default stock scope", args.getString("liveHost").isNullOrBlank() && args.getString("liveSession").isNullOrBlank())
        val serverId = requireNotNull(args.getString("fixtureServerId"))
        val suppliedIncarnation = requireNotNull(args.getString("fixtureCredentialIncarnation"))
        assertTrue("Supplied saved credential incarnation must be explicit", suppliedIncarnation.isNotBlank())
        val (exactId, exactOrigin) = PhysicalFixturePaths.ownerAddress(app, serverId, requireNotNull(supplied))
        val row = requireNotNull(app.container.serverRegistry.find(exactId))
        val owner = if (paired) {
            PhysicalFixturePaths.captureOwner(app, supplied)
        } else {
            assertNull("Retired physical profile keeps metadata but has no credential incarnation", row.credentialIncarnationId)
            assertNull("Retired physical profile has no active connection", row.activeConnection)
            PhysicalFixturePaths.Owner(exactId, suppliedIncarnation, exactOrigin.value)
        }
        val original = if (paired) requireNotNull(PhysicalFixturePaths.connectionStore(app).connection.value)
            else row.savedServer.connection
        assertEquals(expected, original.origin)
        assertEquals("Only the native form's task-owned device may be revoked", DEVICE, original.label)
        assertEquals("Installed pairing state must match this acceptance phase", paired, original.isPaired)
        return Live(app, original, owner)
    }

    @Test fun actualNativeLinksRejectForeignMalformedAndOutsideMountTargetsWithoutChangingOwner() {
        val live = live(paired = true)
        val repository = PhysicalFixturePaths.repository(live.app)
        val before = actualSnapshot(live)
        assertTrue("Controlled stock pane must be present before refusal checks", (before.agents + before.shellPanes).any { it.paneId == PANE && it.host == null && it.session == null })
        val priorScope = repository.selectedScope.value
        val priorSubject = repository.readContext()?.key?.subjectIdentity
        try {
            instrumentation.runOnMainSync { repository.selectSubject(Scope(), null) }
            ActivityScenario.launch<DashboardActivity>(dashboardIntent(live)).use { dashboard ->
                await(dashboard, "the normal native owning dashboard loads before rejection checks") { activity ->
                    val state = PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java).state.value
                    state.snapshot != null && state.savedCopy == null && activity.findViewById<View>(R.id.dashboard_panel).isShown
                }
                dashboard.onActivity { activity ->
                    val actor = requireNotNull(PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java).state.value.originalReadContext)
                    PhysicalFixturePaths.assertActivityOwner(activity, live.owner,
                        NavigationTarget(NavigationTargetKind.SERVER_HOME), actor)
                }
                lateinit var dashboardRepository: com.lateapex.collie.data.CollieRepository
                lateinit var dashboardActor: com.lateapex.collie.data.ScopedReadContext
                dashboard.onActivity { activity ->
                    dashboardRepository = PhysicalFixturePaths.existingActivityDestination(activity).repository
                    dashboardActor = requireNotNull(PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java).state.value.originalReadContext)
                    check(PhysicalFixturePaths.isCurrentActivityActor(activity, dashboardActor))
                }
                val committed = requireNotNull(PhysicalFixturePaths.connectionStore(live.app).captureCommitted())
                val priorPaneIds = paneIds(actualSnapshot(live))
                val links = listOf(
                    "https://example.invalid/completion/pane/$PANE?h=foreign&s=foreign",
                    "http://prod.lateapexllc.com/completion/pane/$PANE",
                    "https://prod.lateapexllc.com/outside-completion/pane/$PANE",
                    "https://unused@prod.lateapexllc.com/completion/pane/$PANE",
                    "https:///completion/pane/$PANE",
                )
                for (link in links) {
                    assertSame("Only the original installed pairing is used for each negative case",
                        live.original, PhysicalFixturePaths.connectionStore(live.app).connection.value)
                    assertEquals("The committed profile owner is unchanged before raw-link dispatch", committed,
                        PhysicalFixturePaths.connectionStore(live.app).captureCommitted())
                    assertEquals("The existing dashboard remains on the original global scope", Scope(), dashboardRepository.selectedScope.value)
                    assertNull("Negative-link checks begin without a selected pane subject", dashboardRepository.readContext()?.key?.subjectIdentity)
                    val intent = Intent(live.app, DashboardActivity::class.java)
                        .setAction(Intent.ACTION_VIEW)
                        .setData(Uri.parse(link))
                    val rawMainMonitor = instrumentation.addMonitor(DashboardActivity::class.java.name, null, false)
                    // The raw-URI DashboardActivity intentionally sanitizes the intent and finishes.
                    // Start it through the normal existing task so the original dashboard can
                    // resume; ActivityScenario.launch(rawIntent) incorrectly requires the
                    // deliberately finishing Activity to reach a started state.
                    try {
                        dashboard.onActivity { activity -> activity.startActivity(intent) }
                        val rejected = monitorReturnedMain(rawMainMonitor)
                        await(dashboard, "invalid raw URI finishes without replacing the owning dashboard") { activity ->
                            val vm = PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java)
                            vm.currentScope == Scope() && vm.state.value.snapshot != null && vm.state.value.savedCopy == null &&
                                activity.findViewById<View>(R.id.dashboard_panel).isShown &&
                                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                                    .singleOrNull() === activity
                        }
                        instrumentation.runOnMainSync {
                            assertTrue("The rejected raw DashboardActivity finished after sanitizing its URI", rejected.isFinishing)
                        }
                        dashboard.onActivity { activity ->
                            val shown = requireNotNull(PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java).state.value.originalReadContext)
                            assertEquals("Refused links retain the actual Dashboard actor key", dashboardActor.key, shown.key)
                            assertTrue("Refused links retain the actual Dashboard lane", dashboardRepository.isCurrent(dashboardActor))
                            assertNotSame("The original owner dashboard resumes after the separate raw DashboardActivity finishes",
                                activity, rejected)
                            assertEquals("A refused native link cannot redirect host/session selection", Scope(), dashboardRepository.selectedScope.value)
                            assertNull("A refused native link cannot select another pane subject", dashboardRepository.readContext()?.key?.subjectIdentity)
                            assertTrue("A refused native link cannot open a protected preview or leave another Activity resumed",
                                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).singleOrNull() === activity)
                        }
                        assertSame("Rejected links cannot replace installed credentials", live.original, PhysicalFixturePaths.connectionStore(live.app).connection.value)
                        assertEquals("Rejected links cannot create/close panes", priorPaneIds, paneIds(actualSnapshot(live)))
                        val after = requireNotNull(PhysicalFixturePaths.connectionStore(live.app).captureCommitted())
                        assertEquals("Rejected links cannot replace the committed profile owner", committed, after)
                    } finally {
                        instrumentation.removeMonitor(rawMainMonitor)
                    }
                }
            }
        } finally { instrumentation.runOnMainSync { repository.selectSubject(priorScope, priorSubject) } }
    }

    @Test fun holdForNormalParentRevocationThenNativeReadRefusalRetiresOnlyOwnedCredential() {
        val live = live(paired = true)
        assertEquals("Parent must explicitly arrange the normal owned-device revocation", "true", args.getString("admissionWaitForParent"))
        val repository = PhysicalFixturePaths.repository(live.app)
        val ownerActor = requireNotNull(repository.readContext())
        val devices = runBlocking { repository.devices(ownerActor) }
        assertTrue("Real paired device list must succeed", devices is ApiResult.Success)
        val listed = (devices as ApiResult.Success).value
        assertTrue("Pairing must be enforced for this real device", listed.enforced && !listed.currentExpired)
        assertEquals(DEVICE, listed.current)
        assertEquals("Exactly the native owned device is current", listOf(DEVICE), listed.devices.filter { it.current && !it.expired }.map { it.label })
        val committed = requireNotNull(PhysicalFixturePaths.connectionStore(live.app).captureCommitted())
        val priorIds = live.app.container.launchIntentStore.all(PhysicalFixturePaths.launchRoute(live.app)).map { it.intent.requestId }.toSet()
        ActivityScenario.launch<PaneActivity>(paneIntent(live)).use { scenario ->
            await(scenario, "original live stock pane is admitted before revocation") { activity ->
                val state = PhysicalFixturePaths.existingViewModel(activity, PaneViewModel::class.java).state.value
                state.pane?.paneId == PANE && state.savedCopy == null && state.canWrite &&
                    state.paneReadContext?.let { it.connection === live.original && PhysicalFixturePaths.isCurrentActivityActor(activity, it) } == true &&
                    activity.findViewById<EditText>(R.id.reply_input).isEnabled
            }
            scenario.onActivity { activity ->
                val actor = requireNotNull(PhysicalFixturePaths.existingViewModel(activity, PaneViewModel::class.java).state.value.paneReadContext)
                PhysicalFixturePaths.assertActivityOwner(activity, live.owner,
                    NavigationTarget(NavigationTargetKind.PANE, Scope(), subjectId = PANE), actor)
            }
            instrumentation.sendStatus(2, Bundle().apply {
                putString("admissionDeviceLabel", DEVICE)
                putString("admissionIncarnation", committed.incarnationId)
                putString("admissionPriorPid", Process.myPid().toString())
                putString("stream", "ADMISSION READY: normal CLI may revoke ONLY the public task-owned label.\n")
            })
            var refusal: ApiFailure.Http? = null
            val until = SystemClock.elapsedRealtime() + 120_000
            while (SystemClock.elapsedRealtime() < until && refusal == null) {
                // A genuine read using the originally captured credential. It never goes into a
                // new store or grants authority; the native pane's own poll/Refresh must retire it.
                val read = runBlocking { repository.snapshot(Scope(), ownerActor) }
                val failure = (read as? ApiResult.Failure)?.error as? ApiFailure.Http
                if (failure?.status == 403 && failure.retiresPairing()) refusal = failure
                else if (read is ApiResult.Failure) fail("Expected live reads until exact server pairing403, got ${read.error.javaClass.simpleName}")
                if (refusal == null) SystemClock.sleep(500)
            }
            assertNotNull("Normal parent CLI revocation must produce an actual pairing403", refusal)
            // Refresh is a shipped read action. No terminal text, Send, keys or launch is attempted.
            onView(withId(R.id.refresh_button)).perform(click())
            onView(withText(R.string.pane_refresh)).perform(click())
            await(scenario, "native refusal closes all original pane write authority") { activity ->
                val state = PhysicalFixturePaths.existingViewModel(activity, PaneViewModel::class.java).state.value
                !state.canWrite && !repository.writesAllowed(Scope(), PANE) &&
                    !activity.findViewById<EditText>(R.id.reply_input).isEnabled &&
                    !activity.findViewById<View>(R.id.send_button).isEnabled &&
                    PhysicalFixturePaths.connectionStore(live.app).connection.value?.isPaired == false
            }
            scenario.onActivity { activity ->
                val state = PhysicalFixturePaths.existingViewModel(activity, PaneViewModel::class.java).state.value
                assertFalse("A cached or retained pane cannot grant writes after revocation", state.canWrite)
                assertTrue("Original live pane actor must be retired", state.paneReadContext?.let { PhysicalFixturePaths.isCurrentActivityActor(activity, it) } != true)
            }
            assertUnpairedProfile(live)
            assertTrue("Read/refusal/navigation must never reserve a new mutation; retirement may erase owned receipts",
                live.app.container.launchIntentStore.all(PhysicalFixturePaths.launchRoute(live.app)).all { it.intent.requestId in priorIds })
        }
    }

    @Test fun actualProcessRestartKeepsRetiredProfileAndRequiresNativePairingRepair() {
        val live = live(paired = false)
        val priorPid = requireNotNull(args.getString("admissionPriorPid")?.toIntOrNull())
        assertNotEquals("Parent must actually restart the isolated app process", priorPid, Process.myPid())
        assertUnpairedProfile(live)
        ActivityScenario.launch<DashboardActivity>(Intent(live.app, DashboardActivity::class.java)
            .putExtra(DashboardActivity.EXTRA_LOCAL_HOME, true)).use { scenario ->
            await(scenario, "retired process returns to the shipped phone-local management home") { activity ->
                visibleTexts(activity.window.decorView).contains(activity.getString(R.string.ms030_local_home)) &&
                    visibleTexts(activity.window.decorView).contains(activity.getString(R.string.ms029_servers_title)) &&
                    activity.findViewById<View>(R.id.reply_input) == null &&
                    activity.findViewById<View>(R.id.send_button) == null
            }
        }
        // An explicit original retired address must render the shipped unavailable state. A
        // phone-local management home does not create the old default ViewModel or pairing form.
        ActivityScenario.launch<DashboardActivity>(dashboardIntent(live)).use { unavailable ->
            await(unavailable, "the exact retired saved destination requires explicit repair") { activity ->
                visibleTexts(activity.window.decorView).contains(activity.getString(R.string.server_destination_unavailable)) &&
                    activity.findViewById<View>(R.id.dashboard_panel) == null &&
                    activity.findViewById<View>(R.id.send_button) == null
            }
        }
        assertUnpairedProfile(live)
    }

    private fun visibleTexts(view: View): List<String> = buildList {
        fun collect(node: View) {
            if (!node.isShown) return
            if (node is android.widget.TextView) add(node.text.toString())
            if (node is android.view.ViewGroup) for (index in 0 until node.childCount) collect(node.getChildAt(index))
        }
        collect(view)
    }

    private fun assertUnpairedProfile(live: Live) {
        PhysicalFixturePaths.assertCredentialRetired(live.app, live.owner.serverId.value, live.owner.origin)
        val row = requireNotNull(live.app.container.serverRegistry.find(live.owner.serverId))
        assertEquals("Retirement preserves the original public origin", live.original.origin, row.savedServer.connection.origin)
        assertEquals("Retirement preserves the original public profile label", DEVICE, row.savedServer.connection.label)
        assertFalse("Retired credentials cannot remain paired or gain new authority", row.savedServer.connection.isPaired)
    }
    private fun actualSnapshot(live: Live): SnapshotResponse {
        val repository = PhysicalFixturePaths.repository(live.app)
        val actor = requireNotNull(repository.readContext(Scope()))
        val result = runBlocking { repository.snapshot(Scope(), actor) }
        assertTrue("Real current stock snapshot must succeed", result is ApiResult.Success)
        return (result as ApiResult.Success).value
    }
    private fun paneIds(snapshot: SnapshotResponse) = (snapshot.agents + snapshot.shellPanes).map { it.paneId }.toSet()
    private fun monitorReturnedMain(monitor: android.app.Instrumentation.ActivityMonitor): DashboardActivity {
        val activity = monitor.waitForActivityWithTimeout(10_000)
        assertNotNull("The raw URI must reach the actual native DashboardActivity boundary", activity)
        val launched = requireNotNull(activity)
        assertTrue("The actual raw URI activity is DashboardActivity", launched is DashboardActivity)
        return launched as DashboardActivity
    }
    private fun dashboardIntent(live: Live) = PhysicalFixturePaths.ownedIntent(
        Intent(live.app, DashboardActivity::class.java), live.owner,
        NavigationTarget(NavigationTargetKind.SERVER_HOME),
    )
    private fun paneIntent(live: Live): Intent {
        val target = NavigationTarget(NavigationTargetKind.PANE, scope = Scope(), subjectId = PANE)
        return PhysicalFixturePaths.ownedIntent(Intent(live.app, PaneActivity::class.java), live.owner, target)
            .putExtra(PaneActivity.EXTRA_PANE_ID, PANE).putExtra(PaneActivity.EXTRA_AGENT, "shell")
            .putExtra(PaneActivity.EXTRA_TITLE, "Disposable native admission acceptance")
    }
    private fun <T : android.app.Activity> await(scenario: ActivityScenario<T>, checkpoint: String, ready: (T) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 45_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var matched = false
            scenario.onActivity { matched = ready(it) }
            if (matched) return
            SystemClock.sleep(100)
        }
        throw AssertionError("Physical admission checkpoint timed out: $checkpoint")
    }
    companion object {
        const val ORIGIN = "https://prod.lateapexllc.com/completion"
        const val PANE = "w1:p1"
        const val DEVICE = "completion Pixel"
    }
}
