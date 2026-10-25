package com.lateapex.collie.ui

import android.app.Activity
import android.content.Intent
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.EncryptedConnectionStore
import com.lateapex.collie.network.PreflightReport
import com.lateapex.collie.network.UpdateCheckResponse
import com.lateapex.collie.network.UpdateRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

@RunWith(RobolectricTestRunner::class)
class SettingsRoutesTest {
    private val application = ApplicationProvider.getApplicationContext<CollieApplication>()
    private lateinit var legacyActivityFixture: LegacyActivityFixture
    private lateinit var owner: SavedFixtureOwner
    private val activityCleanup = mutableListOf<() -> Unit>()

    @Before
    fun installControlledDestinationFixture() {
        assertTrue("Ready fixture starts without saved servers", application.container.serverRegistry.capture().records.isEmpty())
        legacyActivityFixture = LegacyActivityFixture(application)
        owner = LegacyFixtureDependencies.captureOwner(application.container,
            com.lateapex.collie.domain.Connection(com.lateapex.collie.domain.CollieOrigin("https://settings-routes.fixture.invalid/"),
                "Settings route", "fixture-token"), com.lateapex.collie.network.UnavailableFixtureApi)
    }

    @org.junit.After
    fun releaseControlledDestinationFixture() {
        activityCleanup.asReversed().forEach { runCatching { it() } }
        activityCleanup.clear()
        legacyActivityFixture.close()
    }

    private fun <T : Activity> start(controller: ActivityController<T>): ActivityController<T> {
        activityCleanup += { controller.destroy() }
        val activity = controller.get()
        val kind = when (activity) {
            is SettingsActivity -> NavigationTargetKind.SERVER_SETTINGS
            is UpdatesActivity -> NavigationTargetKind.UPDATES
            is PackActivity -> NavigationTargetKind.CREW
            else -> error("Unexpected settings route fixture Activity")
        }
        owner.envelope(NavigationTarget(kind)).putOn(activity.intent)
        return controller.create().start().resume()
    }

    @Test
    fun settingsLinksToDedicatedUpdateAndPackSurfaces() {
        val settings = start(Robolectric.buildActivity(SettingsActivity::class.java)).get()

        settings.findViewById<android.view.View>(R.id.settings_updates_button).performClick()
        assertEquals(UpdatesActivity::class.java.name, shadowOf(settings).nextStartedActivity.component?.className)
        settings.findViewById<android.view.View>(R.id.settings_pack_button).performClick()
        assertEquals(PackActivity::class.java.name, shadowOf(settings).nextStartedActivity.component?.className)
    }

    @Test
    fun settingsHeaderReturnsClearTopToDashboard() {
        val settings = start(Robolectric.buildActivity(SettingsActivity::class.java)).get()

        settings.findViewById<android.view.View>(R.id.settings_back_button).performClick()

        val intent = shadowOf(settings).nextStartedActivity
        assertEquals(DashboardActivity::class.java.name, intent.component?.className)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertTrue(settings.isFinishing)
    }

    @Test
    fun androidSystemBackRetainsNormalActivityStackBehavior() {
        val settings = start(Robolectric.buildActivity(SettingsActivity::class.java)).get()

        settings.onBackPressedDispatcher.onBackPressed()

        assertTrue(settings.isFinishing)
        assertNull(shadowOf(settings).nextStartedActivity)
    }

    @Test
    fun updateAndPackSurfacesAreCapturableAndExposeTheirPrimaryContent() {
        val updates = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()
        val pack = start(Robolectric.buildActivity(PackActivity::class.java)).get()

        assertTrue(updates.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0)
        assertTrue(pack.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0)
        assertNotNull(updates.findViewById<android.view.View>(R.id.updates_checks))
        assertNotNull(updates.findViewById<android.view.View>(R.id.updates_start_button))
        assertFalse(updates.findViewById<android.view.View>(R.id.updates_start_button).isEnabled)
        assertNotNull(pack.findViewById<android.view.View>(R.id.pack_members))
        val updatesRoot = updates.findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as FrameLayout
        assertTrue(updatesRoot.getChildAt(0) is CollieMaxWidthLinearLayout)
    }

    @Test
    fun updateHeaderAlwaysReturnsToSettingsEvenWhenOpenedOutsideSettings() {
        val updates = start(Robolectric.buildActivity(UpdatesActivity::class.java)).get()

        updates.findViewById<android.view.View>(R.id.updates_back_button).performClick()

        assertEquals(
            SettingsActivity::class.java.name,
            shadowOf(updates).nextStartedActivity.component?.className,
        )
        assertTrue(updates.isFinishing)
    }

    @Test
    fun packHeaderReturnsHomeLikeTheWebRoute() {
        val pack = start(Robolectric.buildActivity(PackActivity::class.java)).get()

        pack.findViewById<android.view.View>(R.id.pack_back_button).performClick()

        assertEquals(DashboardActivity::class.java.name, shadowOf(pack).nextStartedActivity.component?.className)
        assertTrue(pack.isFinishing)
    }

    @Test
    fun updateStartRequiresAUsablePreflightAndNoActiveRun() {
        val unchecked = updateState(preflight = null)
        val green = updateState(preflight = PreflightReport(1, "green", emptyList()))
        val red = updateState(preflight = PreflightReport(1, "red", emptyList()))
        val active = green.copy(run = run("restarting"))
        val idle = green.copy(run = run("idle"))

        assertTrue(!UpdateActionGate.canStart(unchecked, busy = false, writeAuthorized = true))
        assertTrue(UpdateActionGate.canStart(green, busy = false, writeAuthorized = true))
        assertTrue(!UpdateActionGate.canStart(green, busy = false, writeAuthorized = false))
        assertTrue(!UpdateActionGate.canStart(red, busy = false, writeAuthorized = true))
        assertTrue(!UpdateActionGate.canStart(active, busy = false, writeAuthorized = true))
        assertTrue(!UpdateActionGate.canStart(green, busy = true, writeAuthorized = true))
        assertTrue(UpdateActionGate.hasActiveRun(active))
        assertEquals("restarting", UpdateActionGate.freshestRun(run("restarting"), run("staging").copy(updatedAt = 0)).state)
        assertEquals("staging", UpdateActionGate.freshestRun(run("restarting"), run("staging").copy(updatedAt = 2)).state)
        assertEquals(null, UpdateActionGate.visibleRun(idle))
        assertEquals("1.6.0", UpdateActionGate.target(green))
    }

    @Test
    fun bridgeStatusComesFromTheSnapshotRatherThanEndpointReachability() {
        assertTrue(SettingsConnectionModel.bridgeConnected("connected"))
        assertFalse(SettingsConnectionModel.bridgeConnected("offline"))
        assertFalse(SettingsConnectionModel.bridgeConnected(null))
    }

    private fun updateState(preflight: PreflightReport?) = UpdateCheckResponse(
        current = "1.5.0",
        latest = "1.6.0",
        latestUrl = null,
        releaseAvailable = true,
        majorAvailable = null,
        majorUrl = null,
        bridgeStale = false,
        checkedAt = 1,
        preflight = preflight,
    )

    private fun run(state: String) = UpdateRun(
        schema = 1,
        state = state,
        from = "1.5.0",
        to = "1.6.0",
        startedAt = 1,
        updatedAt = 1,
        pid = 1,
        attempt = 1,
    )
}
