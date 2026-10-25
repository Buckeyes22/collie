package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.BuildConfig
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises controlled local disconnect and isolated native Add; no fixture operation runs here. */
@RunWith(AndroidJUnit4::class)
class PhysicalPairingAcceptanceTest {
    @get:org.junit.Rule val physicalOwnerRule = PhysicalFixturePaths.ownerRule()

    @Test fun disconnectDisposableAppThroughNativeSettings() {
        val args = InstrumentationRegistry.getArguments()
        val expectedOriginInput = args.getString("expectedOrigin")
        assumeTrue("No controlled native-disconnect requested", expectedOriginInput != null)
        val expectedOrigin = requireNotNull(expectedOriginInput)
        assertTrue("A supplied expectedOrigin must not be blank", expectedOrigin.isNotBlank())
        check(BuildConfig.APPLICATION_ID.endsWith(".completiontest")) {
            "Native disconnect acceptance requires isolated app identity"
        }
        val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as CollieApplication
        val owner = PhysicalFixturePaths.captureOwner(app, expectedOrigin)
        val row = requireNotNull(app.container.serverRegistry.find(owner.serverId))
        val settingsIntent = PhysicalFixturePaths.ownedIntent(
            Intent(app, SettingsActivity::class.java), owner,
            NavigationTarget(NavigationTargetKind.SERVER_SETTINGS),
        )
        ActivityScenario.launch<SettingsActivity>(settingsIntent).use { scenario ->
            scenario.onActivity { activity ->
                PhysicalFixturePaths.assertActivityOwner(activity, owner,
                    NavigationTarget(NavigationTargetKind.SERVER_SETTINGS), null)
            }
            var disconnectEnabled = false
            scenario.onActivity { activity -> disconnectEnabled = activity.findViewById<View>(R.id.disconnect_button).isEnabled }
            assertTrue("The exact paired saved owner must expose local disconnect", disconnectEnabled)
            scenario.onActivity {
                val actor = requireNotNull(PhysicalFixturePaths.existingSettingsAcceptedActor(it))
                PhysicalFixturePaths.assertActivityOwner(it, owner, NavigationTarget(NavigationTargetKind.SERVER_SETTINGS), actor)
            }
            onView(withId(R.id.disconnect_button)).perform(scrollTo(), click())
            onView(withText(R.string.settings_disconnect_confirm_title)).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText(R.string.settings_disconnect)).inRoot(isDialog()).perform(click())
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline &&
                app.container.serverRegistry.find(owner.serverId)?.activeConnection != null) Thread.sleep(100)
            PhysicalFixturePaths.assertCredentialRetired(app, owner.serverId.value, expectedOrigin)
            assertEquals("The saved friendly name and local ID survive credential disconnect",
                row.savedServer.friendlyName, app.container.serverRegistry.find(owner.serverId)?.savedServer?.friendlyName)
        }

        ActivityScenario.launch<DashboardActivity>(Intent(app, DashboardActivity::class.java)
            .putExtra(DashboardActivity.EXTRA_LOCAL_HOME, true)).use { scenario ->
            var dashboardShown = false
            scenario.onActivity { activity ->
                dashboardShown = visibleTexts(activity.window.decorView).contains(activity.getString(R.string.ms030_local_home)) &&
                    visibleTexts(activity.window.decorView).contains(activity.getString(R.string.ms029_servers_title)) &&
                    activity.findViewById<View>(R.id.send_button) == null
            }
            assertTrue("Local disconnect returns to the native phone-local dashboard", dashboardShown)
        }
    }

    @Test fun pairDisposableAppThroughNativeForm() {
        val args = InstrumentationRegistry.getArguments()
        val origin = args.getString("pairingOrigin")
        assumeTrue("No controlled pairing requested", origin != null)
        check(BuildConfig.APPLICATION_ID.endsWith(".completiontest")) {
            "Pairing acceptance requires isolated app identity"
        }
        val code = requireNotNull(args.getString("pairingCode")) { "Private bootstrap code required" }
        val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as CollieApplication
        val navigationRevision = app.container.dashboardNavigation.capture().revision
        check(navigationRevision >= 1) { "The isolated app must have ready navigation state before Add" }
        val intent = ServerPairingActivity.addIntent(app, navigationRevision)
        val scenario = ActivityScenario.launchActivityForResult<ServerPairingActivity>(intent)
        scenario.use {
            awaitPairingForm(it)
            it.onActivity { activity ->
                field(activity, "server-name").setText("Completion acceptance")
                field(activity, "server-origin").setText(requireNotNull(origin))
                field(activity, "device-label").setText("completion Pixel")
                field(activity, "pairing-code").setText(code)
                findTagged(activity.window.decorView, "submit").performClick()
            }
            val completionDeadline = android.os.SystemClock.uptimeMillis() + 30_000
            var doneReady = false
            while (!doneReady && android.os.SystemClock.uptimeMillis() < completionDeadline) {
                scenario.onActivity { activity ->
                    val done = findTagged(activity.window.decorView, "cancel") as android.widget.TextView
                    doneReady = done.isShown && done.isEnabled && done.text.toString() == activity.getString(R.string.server_pairing_done)
                }
                if (!doneReady) android.os.SystemClock.sleep(100)
            }
            assertTrue("The real isolated Add must finish verification and expose native Done", doneReady)
            scenario.onActivity { activity ->
                val done = findTagged(activity.window.decorView, "cancel") as android.widget.TextView
                assertEquals("The actual saved form still offers Done before returning its result", activity.getString(R.string.server_pairing_done), done.text.toString())
                assertTrue("Native Done returns the actual Add result exactly once", done.isShown && done.isEnabled && done.performClick())
            }
            val result = scenario.getResult()
            val saved = requireNotNull(ServerPairingActivity.parseResult(result.resultData)) {
                "The real isolated Add activity must return its committed saved-server identity"
            }
            val owner = PhysicalFixturePaths.assertPairingSaved(app, saved, requireNotNull(origin))
            val dashboard = PhysicalFixturePaths.ownedIntent(Intent(app, DashboardActivity::class.java), owner,
                NavigationTarget(NavigationTargetKind.SERVER_HOME))
            ActivityScenario.launch<DashboardActivity>(dashboard).use { home ->
                val deadline = android.os.SystemClock.uptimeMillis() + 30_000
                var loaded = false
                while (!loaded && android.os.SystemClock.uptimeMillis() < deadline) {
                    home.onActivity { activity ->
                        val state = PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java).state.value
                        loaded = state.snapshot != null && state.savedCopy == null && state.originalReadContext != null &&
                            activity.findViewById<View>(R.id.dashboard_panel)?.isShown == true
                    }
                    if (!loaded) android.os.SystemClock.sleep(100)
                }
                assertTrue("The newly saved exact owner must load the actual native dashboard", loaded)
                val activity = resumedActivity(home)
                val actor = requireNotNull(PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java).state.value.originalReadContext)
                PhysicalFixturePaths.assertActivityOwner(activity, owner,
                    NavigationTarget(NavigationTargetKind.SERVER_HOME), actor)
                var dashboardShown = false
                home.onActivity { dashboardShown = it.findViewById<View>(R.id.dashboard_panel).isShown }
                assertTrue("The exact newly paired saved server must render its live dashboard", dashboardShown)
            }
        }
    }

    private fun visibleTexts(view: View): List<String> = buildList {
        fun collect(node: View) {
            if (!node.isShown) return
            if (node is android.widget.TextView) add(node.text.toString())
            if (node is ViewGroup) for (index in 0 until node.childCount) collect(node.getChildAt(index))
        }
        collect(view)
    }

    private fun awaitPairingForm(scenario: ActivityScenario<ServerPairingActivity>) {
        val deadline = android.os.SystemClock.uptimeMillis() + 10_000
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            var ready = false
            scenario.onActivity { activity ->
                ready = listOf("server-name", "server-origin", "device-label", "pairing-code", "submit")
                    .all { tag -> runCatching { findTagged(activity.window.decorView, tag).isShown }.getOrDefault(false) }
            }
            if (ready) return
            android.os.SystemClock.sleep(50)
        }
        throw AssertionError("The normal isolated native Add form did not finish layout")
    }

    private fun field(activity: ServerPairingActivity, tag: String): EditText =
        findTagged(activity.window.decorView, tag) as? EditText ?: error("Expected native pairing text field")

    private fun findTagged(root: View, tag: String): View {
        if (root.tag == tag) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) {
            runCatching { findTagged(root.getChildAt(index), tag) }.getOrNull()?.let { return it }
        }
        error("Native pairing control is not present")
    }

    private fun resumedActivity(scenario: ActivityScenario<DashboardActivity>): DashboardActivity {
        var activity: DashboardActivity? = null
        scenario.onActivity { activity = it }
        return requireNotNull(activity)
    }
}
