package com.lateapex.collie.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.BuildConfig
import com.lateapex.collie.R
import com.lateapex.collie.LegacyCompatibilityTestApplication
import com.lateapex.collie.diagnostics.DiagnosticsExport
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import com.lateapex.collie.domain.Connection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(application = LegacyCompatibilityTestApplication::class, sdk = [36, 37])
class SettingsActivityTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val fixtures = mutableListOf<SavedSettingsFixture>()

    @Before
    fun resetState() {
        context.getSharedPreferences(NativePreferences.PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @After
    fun resetTheme() {
        fixtures.asReversed().forEach { it.close() }
        fixtures.clear()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    private fun matchingButton(root: View, label: String): android.widget.Button {
        val matches = mutableListOf<android.widget.Button>()
        fun walk(view: View) {
            if (view is android.widget.Button && view.text.toString() == label) matches += view
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(root)
        return matches.single()
    }

    @Test fun savedSettingsActionsRetainTheServerOnlyForServerDestinations() {
        val fixture = openSavedSettings()
        val activity = fixture.activity
        fun route(button: View, target: Class<*>, kind: NavigationTargetKind? = null) {
            assertTrue(button.isEnabled)
            assertTrue(button.performClick())
            val launch = requireNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(target.name, launch.component?.className)
            if (kind == null) assertFalse(launch.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
            else {
                val envelope = (ServerNavigationEnvelope.fromIntent(launch) as NavigationDecodeResult.Valid).envelope
                assertEquals(fixture.owner.serverId, envelope.serverId)
                assertEquals(kind, envelope.target.kind)
            }
        }
        fun button(label: Int) = matchingButton(activity.window.decorView, activity.getString(label))
        route(activity.findViewById(R.id.settings_import_link), LinkImportActivity::class.java)
        route(button(R.string.settings_manage_launchers), LaunchRecipeActivity::class.java, NavigationTargetKind.NEW_LAUNCH)
        route(button(R.string.android_updates_title), AndroidAppUpdatesActivity::class.java)
        route(button(R.string.native_notifications_title), NativeNotificationsActivity::class.java, NavigationTargetKind.NOTIFICATION_ENROLLMENT)
        route(activity.findViewById(R.id.settings_agent_catalog_button), AgentCatalogActivity::class.java, NavigationTargetKind.CATALOG)
        route(activity.findViewById(R.id.settings_licenses_button), LicensesActivity::class.java)
    }

    @Test fun snoozeDurationsAndResumeUseTheSameServerAndRefreshTheControls() {
        val calls = java.util.concurrent.CopyOnWriteArrayList<Long?>()
        val base = settingsApi(listOf(device("S25U-native", current = true)))
        val api = object : CollieApi by base {
            override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<SnapshotResponse> {
                val snapshot = (base.snapshot(connection, scope) as ApiResult.Success).value
                return ApiResult.Success(snapshot.copy(notifications = NotificationState(calls.lastOrNull())), 200)
            }
            override suspend fun setNotificationSnooze(connection: Connection, snoozedUntil: Long?): ApiResult<NotificationState> {
                calls.add(snoozedUntil)
                return ApiResult.Success(NotificationState(snoozedUntil), 200)
            }
        }
        val activity = openSavedSettings(api = api).activity
        fun waitFor(id: Int): View {
            val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            do {
                shadowOf(activity.mainLooper).idle()
                val button = activity.findViewById<View>(id)
                if (button != null && button.isEnabled) return button
                Thread.sleep(5)
            } while (System.nanoTime() < end)
            error("Snooze control did not refresh for $id")
        }
        for ((id, minutes) in listOf(R.id.settings_snooze_30 to 30L, R.id.settings_snooze_60 to 60L,
            R.id.settings_snooze_240 to 240L)) {
            val button = waitFor(id)
            val start = System.currentTimeMillis()
            assertTrue(button.performClick())
            val resume = waitFor(R.id.settings_snooze_resume)
            val scheduled = requireNotNull(calls.last()) - minutes * 60_000
            assertTrue(scheduled in start..System.currentTimeMillis())
            assertTrue(resume.performClick())
            waitFor(id)
            assertNull(calls.last())
        }
        assertEquals(6, calls.size)
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun phoneMaintenanceActionsStayLocalAndLegacyDiscardRequiresConfirmation() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).create().start().resume()
        val activity = controller.get()
        try {
            fun tap(label: Int) {
                assertTrue(matchingButton(activity.window.decorView, activity.getString(label)).performClick())
            }
            tap(R.string.android_updates_title)
            val launch = requireNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(AndroidAppUpdatesActivity::class.java.name, launch.component?.className)
            assertFalse(launch.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
            tap(R.string.offline_migrate_drafts)
            assertTrue(allText(activity.window.decorView).contains(activity.getString(R.string.offline_migration_owner_required)))
            tap(R.string.offline_clear_reads)
            tap(R.string.offline_clear_drafts)
            tap(R.string.offline_discard_legacy)
            val sheet = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
            assertTrue(sheet.isShowing)
            assertTrue(matchingButton(sheet.window!!.decorView, activity.getString(R.string.offline_discard_legacy)).performClick())
            assertFalse(sheet.isShowing)
            assertNull(shadowOf(activity).nextStartedActivity)
            assertFalse(NativePreferences(activity).offlineContentStore.draftsEnabled)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun dashboardActionsCarryTheChosenServerToNewAndOrganize() {
        val fixture = openSavedSettings()
        val intent = fixture.owner.envelope(NavigationTarget(NavigationTargetKind.SERVER_HOME))
            .putOn(Intent(context, DashboardActivity::class.java))
        val controller = Robolectric.buildActivity(DashboardActivity::class.java, intent).create()
        val activity = controller.get()
        try {
            for ((id, kind) in listOf(R.id.new_workflow_button to NavigationTargetKind.NEW_LAUNCH,
                R.id.dashboard_organize_button to NavigationTargetKind.ORGANIZE,
                R.id.setup_settings_button to NavigationTargetKind.SERVER_SETTINGS)) {
                assertTrue(activity.findViewById<View>(id).performClick())
                val launch = requireNotNull(shadowOf(activity).nextStartedActivity)
                val route = (ServerNavigationEnvelope.fromIntent(launch) as NavigationDecodeResult.Valid).envelope
                assertEquals(fixture.owner.serverId, route.serverId)
                assertEquals(kind, route.target.kind)
            }
            assertTrue(activity.findViewById<View>(R.id.dashboard_changes_button).performClick())
            assertNull("No workspace snapshot can authorize navigation", shadowOf(activity).nextStartedActivity)
        } finally { controller.destroy() }
    }

    @Test fun licensesBackClosesOnlyTheLicenseScreen() {
        val controller = Robolectric.buildActivity(LicensesActivity::class.java).create().start().resume()
        val activity = controller.get()
        assertTrue(activity.findViewById<View>(R.id.licenses_back_button).performClick())
        assertTrue(activity.isFinishing)
        assertNull(shadowOf(activity).nextStartedActivity)
        controller.pause().stop().destroy()
    }

    @Test
    fun settingsIsSecureScrollableAndShowsHonestDisconnectedState() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).create().start().resume().get()
        shadowOf(activity.mainLooper).idle()

        assertTrue(
            activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0,
        )
        assertTrue(activity.findViewById<ScrollView>(R.id.settings_scroll).isVerticalScrollBarEnabled)
        assertEquals("Phone-local Settings does not render any server connection value",
            View.GONE, activity.findViewById<View>(R.id.settings_server_controls).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.settings_connection_card).visibility)
        assertEquals(activity.getString(R.string.settings_parity_unknown), activity.findViewById<android.widget.TextView>(R.id.server_version_value).text)
        assertEquals("Server version", activity.getString(R.string.settings_parity_server_build))
        assertEquals(
            "Android app build ${BuildConfig.VERSION_NAME}",
            activity.findViewById<android.widget.TextView>(R.id.settings_build_stamp).text,
        )
        assertEquals("Update Collie", activity.getString(R.string.updates_native_card_title))
        val serverControls = activity.findViewById<View>(R.id.settings_server_controls)
        val legacyDisconnect = activity.findViewById<View>(R.id.disconnect_button)
        assertFalse("Phone-local Settings exposes no server-control card", serverControls.isShown)
        assertFalse("The hidden legacy disconnect view is not reachable by accessibility or touch", legacyDisconnect.isShown)
    }

    @Test
    fun controlsReflectAndPersistDevicePreferences() {
        NativePreferences(context).themeMode = NativePreferences.ThemeMode.DARK
        // The preference listeners are bound during create; forcing Robolectric's synthetic window
        // layout here loops in API 35 ImageView night-mode layout and does not exercise this contract.
        val fixture = openSavedSettings()
        val activity = fixture.activity

        val themes = activity.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(
            R.id.theme_toggle,
        )
        assertEquals(R.id.theme_dark_button, themes.checkedButtonId)
        for ((id, mode) in listOf(
            R.id.theme_light_button to NativePreferences.ThemeMode.LIGHT,
            R.id.theme_dark_button to NativePreferences.ThemeMode.DARK,
            R.id.theme_system_button to NativePreferences.ThemeMode.SYSTEM,
        )) {
            activity.findViewById<View>(id).performClick()
            assertEquals(id, themes.checkedButtonId)
            assertEquals(mode, NativePreferences(context).themeMode)
        }

        val haptics = activity.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
            R.id.haptics_switch,
        )
        assertTrue(haptics.isChecked)
        haptics.performClick()
        assertFalse(NativePreferences(context).hapticsEnabled)
        assertSame("Changing a phone preference leaves the exact saved credential untouched",
            fixture.owner.connection, fixture.owner.checkCurrent().activeConnection)
    }

    @Test
    fun narrowLargeTextShowsFullThemeChoiceLabelsInReachableRows() {
        val activity = openSavedSettings().activity
        val toggle = activity.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.theme_toggle)

        activity.configureResponsiveAppearanceChoices(widthDp = 320, fontScale = 2f)

        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, toggle.layoutParams.height)
        toggle.measure(
            View.MeasureSpec.makeMeasureSpec((272 * activity.resources.displayMetrics.density).toInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        assertEquals("Large text uses a vertical choice group so labels are not ellipsized",
            LinearLayout.VERTICAL, toggle.orientation)
        val floor = activity.resources.getDimensionPixelSize(R.dimen.collie_touch_target)
        listOf(
            R.id.theme_system_button to R.string.settings_theme_system,
            R.id.theme_light_button to R.string.settings_theme_light,
            R.id.theme_dark_button to R.string.settings_theme_dark,
        ).forEach { (viewId, stringId) ->
            val button = activity.findViewById<com.google.android.material.button.MaterialButton>(viewId)
            assertEquals(activity.getString(stringId), button.text.toString())
            assertTrue("Every choice has a measured touch target", button.measuredHeight >= floor)
            assertTrue("Each full-label theme choice keeps a touch target", button.minimumHeight >= floor)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, button.layoutParams.width)
            assertFalse(button.isSingleLine)
        }
        assertEquals("The selected theme remains visible after reflow", R.id.theme_system_button, toggle.checkedButtonId)
    }

    @Test
    fun diagnosticsSwitchDefaultsToOffAndTogglesThePreference() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).create().get()

        val diagnosticsSwitch = activity.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
            R.id.settings_diagnostics_switch,
        )
        assertFalse(diagnosticsSwitch.isChecked)
        diagnosticsSwitch.performClick()
        assertTrue(NativePreferences(context).diagnosticsEnabled)
    }

    @Test
    fun sendDiagnosticsButtonOpensAConfirmSheetNamingSensitiveContent() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).create().start().resume().get()
        shadowOf(activity.mainLooper).idle()

        val button = activity.findViewById<View>(R.id.settings_diagnostics_send_button)
        assertNotNull(button)
        button.performClick()

        val sheet = ShadowDialog.getLatestDialog() as CollieBottomSheetDialog
        assertTrue(sheet.isShowing)
        assertNull(shadowOf(activity).nextStartedActivity)
        assertTrue(matchingButton(sheet.window!!.decorView, activity.getString(R.string.settings_diagnostics_send_title)).performClick())
        assertFalse(sheet.isShowing)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (shadowOf(activity).peekNextStartedActivity() == null && System.nanoTime() < deadline) {
            shadowOf(activity.mainLooper).idle()
            Thread.sleep(5)
        }
        val request = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
        val chooser = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val share = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, share.action)
        assertEquals("application/zip", share.type)
        assertEquals("content", share.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.scheme)
        assertTrue(share.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val export = DiagnosticsExport.exportDir(activity.cacheDir)
        assertTrue(export.listFiles().orEmpty().any { it.isFile && it.length() > 0L })
        assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_CANCELED, null))
        assertFalse("Returning from the chooser must remove the diagnostic archive", export.exists())
    }

    @Test
    fun completeLocalAndServerSettingsSurfacesAreReachable() {
        val activity = openSavedSettings().activity
        shadowOf(activity.mainLooper).idle()

        assertNotNull(activity.findViewById<android.view.View>(R.id.settings_hands_free_switch))
        assertNotNull(activity.findViewById<android.view.View>(R.id.settings_notify_blocked_switch))
        assertNotNull(activity.findViewById<android.view.View>(R.id.settings_snooze_30))
        assertNotNull(activity.findViewById<android.view.View>(R.id.settings_devices_list))
        assertNotNull(activity.findViewById<android.view.View>(R.id.settings_updates_button))
        assertNotNull(activity.findViewById<android.view.View>(R.id.settings_pack_button))
    }

    @Test
    fun cardsFollowCanonicalSettingsOrderAndCapabilityGatesStartClosed() {
        val activity = openSavedSettings().activity
        val content = activity.findViewById<ScrollView>(R.id.settings_scroll).getChildAt(0) as LinearLayout

        assertEquals(
            listOf(
                R.id.settings_pairing_host,
                R.id.settings_theme_card,
                R.id.settings_local_preferences,
                R.id.settings_haptics_card,
                R.id.settings_behavior_preferences,
                R.id.settings_server_controls,
                R.id.settings_connection_card,
                R.id.settings_agent_catalog_button,
                R.id.settings_licenses_button,
                R.id.settings_build_stamp,
            ),
            (0 until content.childCount).map { content.getChildAt(it).id },
        )
        val local = activity.findViewById<LinearLayout>(R.id.settings_local_preferences)
        assertEquals(
            listOf(R.id.settings_parity_terminal_font_card),
            (0 until local.childCount).map { local.getChildAt(it).id },
        )
        val behavior = activity.findViewById<LinearLayout>(R.id.settings_behavior_preferences)
        assertEquals(
            listOf(R.id.settings_parity_hands_free_card, R.id.settings_diagnostics_card, R.id.settings_offline_retention),
            (0 until behavior.childCount).map { behavior.getChildAt(it).id },
        )
        assertEquals(View.GONE, activity.findViewById<View>(R.id.settings_parity_hands_free_card).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.settings_parity_pack_card).visibility)
        assertEquals(null, activity.findViewById<View>(R.id.settings_server_diagnostics))
        assertTrue(activity.findViewById<View>(R.id.settings_updates_button) is LinearLayout)
        assertTrue(activity.findViewById<View>(R.id.settings_pack_button) is LinearLayout)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.settings_agent_catalog_button).visibility)
        assertTrue(activity.findViewById<View>(R.id.settings_offline_retention) is LinearLayout)
        assertFalse(activity.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.settings_saved_drafts_switch).isChecked)
        assertEquals(com.lateapex.collie.data.OfflineContentStore.Retention.OFF, NativePreferences(activity).offlineContentStore.retention)
        assertFalse(NativePreferences(activity).offlineContentStore.draftsEnabled)
    }

    @Test
    fun actualRetentionChoicesAndDraftSwitchRemainIndependentAndDefaultOff() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).create().start().resume()
        val activity = controller.get()
        val store = NativePreferences(activity).offlineContentStore
        val drafts = activity.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.settings_saved_drafts_switch)
        fun awaitChoice(message: String, predicate: () -> Boolean) {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (!predicate() && System.nanoTime() < deadline) {
                shadowOf(activity.mainLooper).idle()
                if (!predicate()) Thread.sleep(5)
            }
            shadowOf(activity.mainLooper).idle()
            assertTrue(message, predicate())
        }
        try {
            assertEquals(com.lateapex.collie.data.OfflineContentStore.Retention.OFF, store.retention)
            assertFalse(drafts.isChecked); assertFalse(store.draftsEnabled)
            activity.findViewById<View>(R.id.settings_offline_retention_one_day).performClick()
            awaitChoice("actual read choice commits without enabling saved drafts") {
                store.retention == com.lateapex.collie.data.OfflineContentStore.Retention.ONE_DAY &&
                    activity.findViewById<View>(R.id.settings_offline_retention_one_day).isSelected
            }
            assertFalse(drafts.isChecked); assertFalse(store.draftsEnabled)
            drafts.isChecked = true
            awaitChoice("actual independent draft consent commits") { store.draftsEnabled && drafts.isChecked }
            assertEquals(com.lateapex.collie.data.OfflineContentStore.Retention.ONE_DAY, store.retention)
            activity.findViewById<View>(R.id.settings_offline_retention_off).performClick()
            awaitChoice("turning reads Off keeps the independent draft choice") {
                store.retention == com.lateapex.collie.data.OfflineContentStore.Retention.OFF &&
                    activity.findViewById<View>(R.id.settings_offline_retention_off).isSelected
            }
            assertTrue(drafts.isChecked); assertTrue(store.draftsEnabled)
            drafts.isChecked = false
            awaitChoice("the actual draft switch returns only its own policy to Off") { !store.draftsEnabled && !drafts.isChecked }
            assertEquals(com.lateapex.collie.data.OfflineContentStore.Retention.OFF, store.retention)
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    fun settingsCardsCarryWebStyleIdentityIconsAndCanonicalHeaderCopy() {
        val activity = openSavedSettings().activity

        assertTrue(activity.findViewById<TextView>(R.id.settings_header_title).text.toString().endsWith("Settings"))
        assertEquals("Back", activity.findViewById<View>(R.id.settings_back_button).contentDescription)
        assertEquals("Updates", activity.getString(R.string.updates_title))
        assertEquals("Crew overview", activity.getString(R.string.settings_pack_title))
        assertEquals("Diagnostics for this device.", activity.getString(R.string.settings_connection_description))

        listOf(
            R.id.settings_theme_card,
            R.id.settings_parity_terminal_font_card,
            R.id.settings_haptics_card,
            R.id.settings_parity_hands_free_card,
            R.id.settings_parity_notify_card,
            R.id.settings_parity_snooze_card,
            R.id.settings_parity_updates_card,
            R.id.settings_parity_devices_card,
            R.id.settings_parity_pack_card,
            R.id.settings_connection_card,
        ).forEach { cardId ->
            val icon = firstImage(activity.findViewById(cardId))
            assertNotNull("card $cardId should expose a leading identity icon", icon)
            assertNotNull("card $cardId icon should have a native drawable", icon?.drawable)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, icon?.importantForAccessibility)
        }
    }

    @Test
    fun settingsHeaderAndInteractiveRowsPreserveTheFortyEightDpTapFloor() {
        val activity = openSavedSettings().activity
        val floor = activity.resources.getDimensionPixelSize(R.dimen.collie_touch_target)
        val back = activity.findViewById<View>(R.id.settings_back_button)

        assertEquals(floor, back.layoutParams.width)
        assertEquals(floor, back.layoutParams.height)
        listOf(
            R.id.theme_system_button,
            R.id.theme_light_button,
            R.id.theme_dark_button,
            R.id.haptics_switch,
            R.id.settings_hands_free_switch,
        ).forEach { viewId ->
            val view = activity.findViewById<View>(viewId)
            assertTrue("view $viewId should retain a 48dp height", view.layoutParams.height >= floor)
        }
        assertTrue(activity.findViewById<View>(R.id.settings_updates_button).minimumHeight >= floor)
        assertTrue(activity.findViewById<View>(R.id.settings_pack_button).minimumHeight >= floor)
    }

    @Test
    fun dashboardGearNavigatesToSettingsActivity() {
        val owner = openSavedSettings()
        val dashboardIntent = owner.owner.envelope(NavigationTarget(NavigationTargetKind.SERVER_HOME))
            .putOn(Intent(context, DashboardActivity::class.java))
        val activity = Robolectric.buildActivity(DashboardActivity::class.java, dashboardIntent).create().get()

        activity.findViewById<android.view.View>(R.id.settings_button).performClick()

        val intent = shadowOf(activity).nextStartedActivity
        assertNotNull(intent)
        assertEquals(SettingsActivity::class.java.name, intent.component?.className)
        val destination = (ServerNavigationEnvelope.fromIntent(intent) as NavigationDecodeResult.Valid).envelope
        assertEquals(owner.owner.serverId, destination.serverId)
        assertEquals(NavigationTargetKind.SERVER_SETTINGS, destination.target.kind)
    }

    @Test
    fun setupGearAlsoNavigatesToSettingsActivity() {
        // The ownerless local-home screen exposes Settings by its visible label, not by the
        // server-dashboard setup gear ID. This route must stay phone-local.
        val controller = Robolectric.buildActivity(DashboardActivity::class.java,
            Intent(context, DashboardActivity::class.java).putExtra(DashboardActivity.EXTRA_LOCAL_HOME, true))
            .create().start().resume().visible()
        val activity = controller.get()
        assertTrue(matchingButton(activity.window.decorView, activity.getString(R.string.startup_storage_recovery_updates)).performClick())
        val updates = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(AndroidAppUpdatesActivity::class.java.name, updates.component?.className)
        assertFalse(updates.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
        assertTrue(matchingButton(activity.window.decorView, activity.getString(R.string.ms029_servers_title)).performClick())
        val settingsLabel = activity.getString(R.string.startup_storage_recovery_settings)
        fun findText(view: View): List<View> = when (view) {
            is TextView -> if (view.text.toString() == settingsLabel) listOf(view) else emptyList()
            is ViewGroup -> (0 until view.childCount).flatMap { findText(view.getChildAt(it)) }
            else -> emptyList()
        }
        val visibleSettingsAction = findText(activity.window.decorView).singleOrNull { it.isShown }
        assertNotNull("The ownerless local-home surface exposes its visible phone Settings action", visibleSettingsAction)
        requireNotNull(visibleSettingsAction).performClick()

        val intent = shadowOf(activity).nextStartedActivity
        assertNotNull(intent)
        assertEquals(SettingsActivity::class.java.name, intent.component?.className)
        assertFalse("Phone Settings receives no saved destination", intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
        assertNull("Phone Settings route has no raw destination URI", intent.data)
        assertTrue("Phone Settings route carries no owner-bearing extras", intent.extras?.keySet().isNullOrEmpty())
        val settings = Robolectric.buildActivity(SettingsActivity::class.java, intent).create().start().resume()
        assertEquals(View.GONE, settings.get().findViewById<View>(R.id.settings_server_controls).visibility)
        settings.pause().stop().destroy()
        controller.pause().stop().destroy()
    }

    @Test
    fun settingsEntryExtrasAreNormalizedAndConsumedOnlyOnce() {
        val intent = SettingsActivity.intent(context, focusDevices = true)

        assertEquals(SettingsEntryRequest(focusDevices = true), SettingsEntryRequest.consume(intent))
        assertEquals(setOf<String>(), intent.extras?.keySet().orEmpty())
        assertFalse(intent.hasExtra(SettingsActivity.EXTRA_FOCUS_DEVICES))
        assertEquals(SettingsEntryRequest(focusDevices = false), SettingsEntryRequest.consume(intent))
    }

    @Test
    fun freshInstallHasNoPrivateOriginAndReviewsUnknownLinksWithoutInstallingCredentials() {
        val app = context.applicationContext as LegacyCompatibilityTestApplication
        val before = app.container.serverRegistry.capture()
        assertTrue(before.records.isEmpty())
        val ordinary = Robolectric.buildActivity(DashboardActivity::class.java).create().get()
        assertFalse(ActivityServerDestination.retain(ordinary, app.container).hasLane)
        assertTrue(allText(ordinary.window.decorView).any {
            it.contains(ordinary.getString(R.string.startup_servers_onboarding)) ||
                it.contains(ordinary.getString(R.string.startup_servers_choose))
        })
        val main = Robolectric.buildActivity(MainActivity::class.java,
            Intent(context, MainActivity::class.java).setData(Uri.parse("https://collie.example.com/pane/w1:p1/history")))
            .create()
        val activity = main.get()
        assertTrue(activity.isFinishing)
        assertNull(activity.intent.data)
        val reviewIntent = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(LinkImportActivity::class.java.name, reviewIntent.component?.className)
        val review = Robolectric.buildActivity(LinkImportActivity::class.java, reviewIntent).create().start().resume()
        val status = review.get().findViewById<TextView>(R.id.link_import_status).text.toString()
        assertTrue(status.contains("collie.example.com"))
        assertNull(shadowOf(review.get()).nextStartedActivity)
        assertEquals(before, app.container.serverRegistry.capture())
        review.pause().stop().destroy(); main.destroy(); ordinary.finish()
    }

    @Test
    fun settingsDeepLinkRejectsAnotherServerAfterConnectionIsConfigured() {
        val saved = openSavedSettings()
        val app = context.applicationContext as LegacyCompatibilityTestApplication
        val before = app.container.serverRegistry.capture()
        val main = Robolectric.buildActivity(MainActivity::class.java,
            Intent(context, MainActivity::class.java).setData(Uri.parse("https://other.example.com/settings?pair=ABCD-EF23")))
            .create()
        val activity = main.get()
        assertTrue(activity.isFinishing)
        assertNull(activity.intent.data)
        val reviewIntent = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(LinkImportActivity::class.java.name, reviewIntent.component?.className)
        val review = Robolectric.buildActivity(LinkImportActivity::class.java, reviewIntent).create().start().resume()
        val status = review.get().findViewById<TextView>(R.id.link_import_status).text.toString()
        assertTrue(status.contains("other.example.com"))
        assertFalse(status.contains("ABCD-EF23"))
        assertNull(shadowOf(review.get()).nextStartedActivity)
        assertEquals(before, app.container.serverRegistry.capture())
        review.get().findViewById<View>(R.id.link_import_continue).performClick()
        val dashboardIntent = requireNotNull(shadowOf(review.get()).nextStartedActivity)
        assertEquals(DashboardActivity::class.java.name, dashboardIntent.component?.className)
        val dashboard = Robolectric.buildActivity(DashboardActivity::class.java, dashboardIntent).create()
        val pairingIntent = requireNotNull(shadowOf(dashboard.get()).nextStartedActivity)
        assertEquals(ServerPairingActivity::class.java.name, pairingIntent.component?.className)
        assertTrue(pairingIntent.hasExtra(ServerPairingActivity.EXTRA_IMPORT_TICKET))
        assertFalse(pairingIntent.extras!!.keySet().any { it.contains("code", true) || it.contains("uri", true) })
        val pairingController = Robolectric.buildActivity(ServerPairingActivity::class.java, pairingIntent).create().start().resume()
        val form = pairingController.get().findViewById<ViewGroup>(android.R.id.content)
        assertEquals("https://other.example.com/", form.findViewWithTag<android.widget.EditText>("server-origin").text.toString())
        assertEquals("ABCD-EF23", form.findViewWithTag<android.widget.EditText>("pairing-code").text.toString())
        assertNull(shadowOf(pairingController.get()).nextStartedActivity)
        assertEquals(before, app.container.serverRegistry.capture())
        pairingController.pause().stop().destroy(); dashboard.destroy(); review.pause().stop().destroy(); main.destroy()
    }

    @Test
    fun settingsDeepLinkPassesExplicitPairingEntryExtras() {
        val saved = openSavedSettings(paired = false)
        val app = context.applicationContext as LegacyCompatibilityTestApplication
        val before = app.container.serverRegistry.capture()
        val uri = Uri.parse(saved.owner.connection.origin.value).buildUpon()
            .path("/settings")
            .appendQueryParameter("pair", "abcd-ef23")
            .fragment("paired-devices")
            .build()
        val main = Robolectric.buildActivity(MainActivity::class.java,
            Intent(context, MainActivity::class.java).setData(uri)).create()
        val activity = main.get()
        assertNull(activity.intent.data)
        val previewIntent = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(LinkImportActivity::class.java.name, previewIntent.component?.className)
        assertNull(previewIntent.data)
        assertEquals(setOf(LinkImportHandoff.EXTRA_ID), previewIntent.extras!!.keySet())
        val preview = Robolectric.buildActivity(LinkImportActivity::class.java, previewIntent).create().start().resume()
        assertFalse(preview.get().findViewById<android.widget.TextView>(R.id.link_import_status).text.contains("ABCD-EF23"))
        assertNull(shadowOf(preview.get()).nextStartedActivity)
        assertTrue(preview.get().findViewById<android.view.View>(R.id.link_import_continue).performClick())
        val confirmedIntent = requireNotNull(shadowOf(preview.get()).nextStartedActivity)
        assertNull(confirmedIntent.data)
        assertEquals(setOf(LinkImportHandoff.EXTRA_ID), confirmedIntent.extras!!.keySet())
        val confirmedMain = Robolectric.buildActivity(DashboardActivity::class.java, confirmedIntent).create()
        val pairingIntent = requireNotNull(shadowOf(confirmedMain.get()).nextStartedActivity)
        assertEquals(ServerPairingActivity::class.java.name, pairingIntent.component?.className)
        assertTrue(pairingIntent.hasExtra(ServerPairingActivity.EXTRA_IMPORT_TICKET))
        assertFalse(pairingIntent.extras!!.keySet().any { it.contains("code", true) || it.contains("uri", true) })
        assertEquals(saved.owner.serverId.value, pairingIntent.getStringExtra(ServerPairingActivity.EXTRA_SERVER_ID))
        assertEquals(saved.owner.credentialIncarnation,
            pairingIntent.getStringExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION))
        val pairingController = Robolectric.buildActivity(ServerPairingActivity::class.java, pairingIntent).create().start().resume()
        val pairing = pairingController.get()
        assertEquals("The reviewed code appears only in the native pairing field", "ABCD-EF23",
            pairing.findViewById<ViewGroup>(android.R.id.content).findViewWithTag<android.widget.EditText>("pairing-code").text.toString())
        assertNull("Preview and Continue never pair without a Pair tap", shadowOf(pairing).nextStartedActivity)
        assertEquals(before, app.container.serverRegistry.capture())
        pairingController.pause().stop().destroy(); confirmedMain.destroy(); preview.pause().stop().destroy(); main.destroy()
    }

    @Test
    fun unpairedSettingsLeadsWithThePairingCard() {
        val fixture = openSavedSettings(paired = false)
        val activity = fixture.activity
        // A.9: the pairing card is the first card on the screen, above Appearance.
        val host = activity.findViewById<LinearLayout>(R.id.settings_pairing_host)
        assertEquals(R.id.settings_parity_pairing_card, host.getChildAt(0).id)
        val page = host.parent as LinearLayout
        assertEquals(0, page.indexOfChild(host))
        assertNull(activity.findViewById<View?>(R.id.settings_parity_push_card))
        assertTrue("Repair is presented as a saved-owner action", activity.findViewById<View>(R.id.settings_pair_button).isEnabled)
        activity.findViewById<View>(R.id.settings_pair_button).performClick()
        val repairIntent = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(ServerPairingActivity::class.java.name, repairIntent.component?.className)
        assertEquals(fixture.owner.serverId.value, repairIntent.getStringExtra(ServerPairingActivity.EXTRA_SERVER_ID))
        assertEquals(fixture.owner.credentialIncarnation,
            repairIntent.getStringExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION))
        assertFalse(repairIntent.extras!!.keySet().any { it.contains("code", true) })
    }

    @Test
    fun pairingCardMatchesTheSetupScreenAndKeepsTheCardGap() {
        // S25 Ultra, 2026-09-10: the card sat flush on Appearance and its primary action was an
        // outlined pill where the setup screen uses the filled button for the same action.
        val activity = openSavedSettings(paired = false).activity
        val submit = activity.findViewById<com.google.android.material.button.MaterialButton>(R.id.settings_pair_button)
        assertEquals(
            androidx.core.content.ContextCompat.getColor(activity, R.color.collie_primary),
            submit.backgroundTintList!!.defaultColor,
        )
        assertEquals(
            (12 * activity.resources.displayMetrics.density).toInt(),
            (submit.layoutParams as ViewGroup.MarginLayoutParams).topMargin,
        )
        val card = activity.findViewById<View>(R.id.settings_parity_pairing_card)
        assertEquals(
            activity.resources.getDimensionPixelSize(R.dimen.collie_card_gap),
            (card.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin,
        )
    }

    @Test
    fun pairingFormsAreHiddenFromAutofill() {
        // Bitwarden offered "Save password?" for the one-time pairing code; its system dialog held
        // focus and blocked 36 device tests on the S25 Ultra (2026-09-11). A single-use code is not
        // a credential to store, so neither pairing form takes part in autofill.
        val settings = openSavedSettings(paired = false).activity
        settings.findViewById<View>(R.id.settings_pair_button).performClick()
        val repairIntent = requireNotNull(shadowOf(settings).nextStartedActivity)
        val repair = Robolectric.buildActivity(ServerPairingActivity::class.java, repairIntent).create().start().resume().get()
        val app = context.applicationContext as LegacyCompatibilityTestApplication
        val add = Robolectric.buildActivity(ServerPairingActivity::class.java,
            ServerPairingActivity.addIntent(context, app.container.dashboardNavigation.capture().revision)).create().start().resume().get()
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
            repair.findViewById<ViewGroup>(android.R.id.content).getChildAt(0).importantForAutofill)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
            add.findViewById<ViewGroup>(android.R.id.content).getChildAt(0).importantForAutofill)
        // A single-use code is not a password for autofill to save. It also opts out of IME
        // personalization, while the host window remains FLAG_SECURE.
        val passwordVariations = setOf(
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )
        listOf(repair, add).forEach { pairing ->
            val field = pairing.findViewById<ViewGroup>(android.R.id.content)
                .findViewWithTag<android.widget.EditText>("pairing-code")
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, field.importantForAutofill)
            assertFalse(field.isSaveEnabled)
            assertFalse(field.inputType and android.text.InputType.TYPE_MASK_VARIATION in passwordVariations)
            assertTrue(field.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
            assertTrue(pairing.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
        }
        repair.finish(); add.finish()
    }

    @Test
    fun pairedSettingsHasNoPairingCardAndNoZenCard() {
        val activity = openSavedSettings(paired = true, devices = listOf(device("S25U-native", true))).activity
        assertNull(activity.findViewById<View?>(R.id.settings_parity_pairing_card))
        assertNull(activity.findViewById<View?>(R.id.settings_parity_zen_card))
    }

    @Test
    fun disconnectIsARedFilledButton() {
        val activity = openSavedSettings(paired = true, devices = listOf(device("S25U-native", true))).activity
        val button = activity.findViewById<com.google.android.material.button.MaterialButton>(R.id.disconnect_button)
        assertEquals(
            androidx.core.content.ContextCompat.getColor(activity, R.color.collie_destructive),
            button.backgroundTintList!!.defaultColor,
        )
    }

    @Test
    fun ownDeviceRowSaysUnpair() {
        val activity = openSavedSettings(paired = true, devices = listOf(device("S25U-native", current = true))).activity
        val row = activity.findViewById<View>(R.id.settings_device_current_action) as TextView
        assertEquals(activity.getString(R.string.settings_unpair), row.text.toString())
    }

    @Test
    fun pairingFieldUsesTheIsolatedNativeForm() {
        val settings = openSavedSettings(paired = false).activity
        settings.findViewById<View>(R.id.settings_pair_button).performClick()
        val intent = requireNotNull(shadowOf(settings).nextStartedActivity)
        val pairing = Robolectric.buildActivity(ServerPairingActivity::class.java, intent).create().start().resume().get()
        val field = requireNotNull(pairing.findViewById<ViewGroup>(android.R.id.content)
            .findViewWithTag<android.widget.EditText>("pairing-code"))
        assertEquals(pairing.getString(R.string.server_pairing_code), field.hint.toString())
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, field.importantForAutofill)
        pairing.finish()
    }

    @Test
    fun aTokenTheBridgeNoLongerRecognisesStillOffersThePairingCard() {
        // After `collie devices revoke` the phone still holds its old token. The bridge's device
        // list has no current device, and the pre-plan Settings offered the form then; the
        // pairing-first rework keyed only on the local token (NativeInteractionTest caught it).
        val activity = openSavedSettings(paired = true, devices = listOf(device("s24u", current = false))).activity
        val card = activity.findViewById<View>(R.id.settings_parity_pairing_card)
        assertNotNull(card)
        assertEquals(View.VISIBLE, card.visibility)
        val host = activity.findViewById<LinearLayout>(R.id.settings_pairing_host)
        assertEquals(R.id.settings_parity_pairing_card, host.getChildAt(0).id)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun choosingShippedTypefaceCancelsPendingOperatorDownloadAndKeepsTheNewChoice() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val face = OperatorFontRow("Fixture Face", "fixture-face.woff2", "400")
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        val requests = mutableListOf<OperatorFontRow>()
        var cancelled = false
        val api = object : CollieApi by settingsApi(emptyList(), listOf(face)) {
            override suspend fun operatorFont(connection: Connection, row: OperatorFontRow): ApiResult<ByteArray> {
                requests.add(row)
                try {
                    held.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelled = true
                    throw e
                }
                return ApiResult.Failure(ApiFailure.Timeout)
            }
        }
        val fixture = openSavedSettings(api = api, awaitDevices = false)
        try {
            runCurrent()
            val activity = fixture.activity
            val button = activity.findViewById<TextView>(R.id.settings_ui_typeface_value)
            fun choose(label: String) {
                assertTrue(button.performClick())
                val sheet = requireNotNull(ShadowDialog.getLatestDialog())
                assertTrue(matchingButton(sheet.window!!.decorView, label).performClick())
                assertFalse(sheet.isShowing)
            }
            choose(face.family)
            runCurrent()
            assertEquals(listOf(face), requests)
            assertFalse(cancelled)
            val shipped = activity.getString(R.string.settings_ui_typeface_grotesk)
            choose(shipped)
            runCurrent()
            assertTrue("Selecting the shipped face must cancel the previous fetch", cancelled)
            held.complete(Unit)
            runCurrent()
            assertEquals(shipped, button.text.toString())
            assertNull(NativePreferences(context).operatorTypefaceSelection)
            assertEquals(NativePreferences.UiTypeface.GROTESK, NativePreferences(context).uiTypeface)
        } finally {
            held.complete(Unit)
            fixture.close()
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun operatorRowsAreReadmittedAfterActorRetirementWithoutConnectionOrScopeChange() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val original = Connection(OriginValidator().requireValid("https://settings-fixture.example.test/"), "phone", "fixture-pairing")
        var rows = listOf(OperatorFontRow("Original Face", "original-face.woff2", "400"))
        var configs = 0
        var timestamp = 1L
        val api = object : CollieApi by com.lateapex.collie.network.CollieApiClient(
            okhttp3.OkHttpClient(), kotlinx.serialization.json.Json { ignoreUnknownKeys = true },
        ) {
            override suspend fun config(connection: Connection, scope: Scope): ApiResult<BridgeConfigResponse> {
                configs++
                return ApiResult.Success(BridgeConfigResponse(operatorFonts = rows), 200)
            }
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(
                SnapshotResponse("connected", agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = timestamp++), 200,
            )
            override suspend fun health(connection: Connection) = ApiResult.Success(HealthResponse(true, "1.21.0", false, "solo"), 200)
            override suspend fun devices(connection: Connection): ApiResult<DevicesResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun notificationPreferences(connection: Connection): ApiResult<NotifyPreferences> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun cacheWatchList(connection: Connection): ApiResult<CacheWatchListResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun updateState(connection: Connection): ApiResult<UpdateCheckResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun crew(connection: Connection): ApiResult<CrewStatusResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
        }
        val fixture = openSavedSettings(api = api, connection = original, awaitDevices = false)
        val repository = fixture.repository
        val controller = fixture.controller
        fun choices(): List<String> {
            controller.get().findViewById<View>(R.id.settings_ui_typeface_value).performClick()
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            fun text(view: View): List<String> = (if (view is TextView) listOf(view.text.toString()) else emptyList()) +
                (if (view is ViewGroup) (0 until view.childCount).flatMap { text(view.getChildAt(it)) } else emptyList())
            return text(dialog.window!!.decorView).also { dialog.dismiss() }
        }
        try {
            runCurrent()
            assertTrue(choices().contains("Original Face"))
            val admitted = requireNotNull(repository.readContext())
            // A real shipped-font preference does not retire its actor or remove admitted rows.
            controller.get().findViewById<View>(R.id.settings_ui_typeface_value).performClick()
            val sheet = requireNotNull(ShadowDialog.getLatestDialog())
            fun choose(view: View): Boolean {
                val label = controller.get().getString(R.string.settings_ui_typeface_aldrich)
                if (view is TextView && view.text.toString() in setOf(label, controller.get().getString(R.string.settings_parity_selected_choice, label))) return view.performClick()
                return view is ViewGroup && (0 until view.childCount).any { choose(view.getChildAt(it)) }
            }
            assertTrue(choose(sheet.window!!.decorView)); runCurrent()
            assertTrue(repository.isCurrent(admitted))
            assertTrue(choices().contains("Original Face"))
            val before = configs
            rows = listOf(OperatorFontRow("Fresh Face", "fresh-face.woff2", "400"))
            repository.proxyIdentityChanged()
            runCurrent()
            assertFalse(repository.isCurrent(admitted))
            assertFalse(choices().contains("Original Face"))
            // A newly admitted live read changes readSource without changing connection/scope.
            repository.snapshot(); runCurrent()
            assertTrue(configs > before)
            assertTrue(choices().contains("Fresh Face"))
            assertFalse(choices().contains("Original Face"))
            val readmitted = configs
            repository.snapshot(); runCurrent()
            assertEquals("Ordinary same-actor snapshot ticks do not refetch the font catalog", readmitted, configs)
            assertSame(original, fixture.owner.checkCurrent().activeConnection)
            assertEquals(Scope(), repository.selectedScope.value)
        } finally {
            if (controller.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) controller.pause().stop()
            fixture.close()
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anInitialUnadmittedFontCatalogRetriesAfterSettingsReadsSettleOnTheSameActor() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val original = Connection(OriginValidator().requireValid("https://settings-fixture.example.test/"), "phone", "fixture-pairing")
        val health = kotlinx.coroutines.CompletableDeferred<Unit>()
        var admitConfig = false
        var configs = 0
        val api = object : CollieApi by CollieApiClient(okhttp3.OkHttpClient(), kotlinx.serialization.json.Json { ignoreUnknownKeys = true }) {
            override suspend fun config(connection: Connection, scope: Scope): ApiResult<BridgeConfigResponse> {
                configs++
                return if (admitConfig) ApiResult.Success(BridgeConfigResponse(operatorFonts = listOf(OperatorFontRow("Fresh Face", "fresh-face.woff2", "400"))), 200)
                else ApiResult.Failure(ApiFailure.Protocol("Initial admission is temporarily unavailable"))
            }
            override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<SnapshotResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun health(connection: Connection): ApiResult<HealthResponse> {
                health.await()
                return ApiResult.Success(HealthResponse(true, "1.21.0", false, "solo"), 200)
            }
            override suspend fun devices(connection: Connection): ApiResult<DevicesResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun notificationPreferences(connection: Connection): ApiResult<NotifyPreferences> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun cacheWatchList(connection: Connection): ApiResult<CacheWatchListResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun updateState(connection: Connection): ApiResult<UpdateCheckResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun crew(connection: Connection): ApiResult<CrewStatusResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
        }
        val fixture = openSavedSettings(api = api, connection = original, awaitDevices = false)
        val repository = fixture.repository
        val actor = requireNotNull(repository.readContext())
        val controller = fixture.controller
        fun offered(): Boolean {
            controller.get().findViewById<View>(R.id.settings_ui_typeface_value).performClick()
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            fun contains(view: View): Boolean = view is TextView && view.text.toString() == "Fresh Face" ||
                view is ViewGroup && (0 until view.childCount).any { contains(view.getChildAt(it)) }
            return contains(dialog.window!!.decorView).also { dialog.dismiss() }
        }
        try {
            runCurrent()
            assertTrue(configs > 0)
            assertFalse(offered())
            assertTrue(repository.isCurrent(actor))
            assertTrue(repository.readSource.value is ReadSourceState.Unavailable)
            val initialAttempts = configs
            admitConfig = true
            health.complete(Unit); runCurrent()
            assertTrue("A completed Settings refresh must perform a new config read", configs > initialAttempts)
            assertTrue("Only the newly admitted config may offer the real operator row", offered())
            assertTrue(repository.isCurrent(actor))
            assertTrue(repository.readSource.value is ReadSourceState.Unavailable)
            assertSame(original, fixture.owner.checkCurrent().activeConnection)
        } finally {
            if (controller.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) controller.pause().stop()
            fixture.close(); Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aHeldRetryCannotPublishAnOperatorRowAfterSettingsStops() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val original = Connection(OriginValidator().requireValid("https://settings-fixture.example.test/"), "phone", "fixture-pairing")
        val health = kotlinx.coroutines.CompletableDeferred<Unit>()
        val retryResponse = kotlinx.coroutines.CompletableDeferred<Unit>()
        var admitConfig = false
        var configs = 0
        val api = object : CollieApi by CollieApiClient(okhttp3.OkHttpClient(), kotlinx.serialization.json.Json { ignoreUnknownKeys = true }) {
            override suspend fun config(connection: Connection, scope: Scope): ApiResult<BridgeConfigResponse> {
                configs++
                if (!admitConfig) return ApiResult.Failure(ApiFailure.Protocol("Initial admission is temporarily unavailable"))
                // A held external read deliberately ignores cancellation until its response arrives.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { retryResponse.await() }
                return ApiResult.Success(BridgeConfigResponse(operatorFonts = listOf(OperatorFontRow("Fresh Face", "fresh-face.woff2", "400"))), 200)
            }
            override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<SnapshotResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun health(connection: Connection): ApiResult<HealthResponse> {
                health.await()
                return ApiResult.Success(HealthResponse(true, "1.21.0", false, "solo"), 200)
            }
            override suspend fun devices(connection: Connection): ApiResult<DevicesResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun notificationPreferences(connection: Connection): ApiResult<NotifyPreferences> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun cacheWatchList(connection: Connection): ApiResult<CacheWatchListResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun updateState(connection: Connection): ApiResult<UpdateCheckResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
            override suspend fun crew(connection: Connection): ApiResult<CrewStatusResponse> = ApiResult.Failure(ApiFailure.Protocol("Not declared"))
        }
        val fixture = openSavedSettings(api = api, connection = original, awaitDevices = false)
        val repository = fixture.repository
        val actor = requireNotNull(repository.readContext())
        val controller = fixture.controller
        fun offered(): Boolean {
            controller.get().findViewById<View>(R.id.settings_ui_typeface_value).performClick()
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            fun contains(view: View): Boolean = view is TextView && view.text.toString() == "Fresh Face" ||
                view is ViewGroup && (0 until view.childCount).any { contains(view.getChildAt(it)) }
            return contains(dialog.window!!.decorView).also { dialog.dismiss() }
        }
        try {
            runCurrent()
            assertTrue(configs > 0)
            assertFalse(offered())
            assertTrue(repository.isCurrent(actor))
            assertTrue(repository.readSource.value is ReadSourceState.Unavailable)
            val initialAttempts = configs
            admitConfig = true
            health.complete(Unit); runCurrent()
            assertTrue("The retry must actually dispatch before stop", configs > initialAttempts)
            assertFalse("The held reply must not yet offer a row", offered())
            controller.pause().stop()
            retryResponse.complete(Unit); runCurrent()
            assertTrue("Stopping Settings does not retire the profile's original actor", repository.isCurrent(actor))
            admitConfig = false
            controller.start().resume()
            // Inspect the real picker before the restarted collector can admit another config.
            assertFalse("A response received while stopped must not leak its row on resume", offered())
            runCurrent()
            assertFalse(offered())
            assertSame(original, fixture.owner.checkCurrent().activeConnection)
        } finally {
            if (controller.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) controller.pause().stop()
            fixture.close()
            health.complete(Unit); retryResponse.complete(Unit); runCurrent()
            Dispatchers.resetMain()
        }
    }

    private inner class SavedSettingsFixture(
        val app: LegacyCompatibilityTestApplication,
        val owner: SavedFixtureOwner,
        val controller: org.robolectric.android.controller.ActivityController<SettingsActivity>,
    ) : AutoCloseable {
        private var closed = false
        val activity get() = controller.get()
        val repository get() = requireNotNull(LegacyFixtureDependencies.repository(app.container, owner))
        override fun close() {
            if (closed) return
            closed = true
            runCatching { controller.pause().stop().destroy() }
            LegacyFixtureDependencies.close(app.container)
        }
    }

    private fun openSavedSettings(
        paired: Boolean = true,
        devices: List<com.lateapex.collie.network.DeviceRecord> =
            if (paired) listOf(device("S25U-native", current = true)) else emptyList(),
        api: CollieApi = settingsApi(devices),
        connection: Connection = Connection(OriginValidator().requireValid("https://settings-fixture.example.test/"),
            "S25U-native", "fixture-token-settings"),
        awaitDevices: Boolean = true,
    ): SavedSettingsFixture {
        val app = context.applicationContext as LegacyCompatibilityTestApplication
        LegacyFixtureDependencies.arm(app.container)
        val owner = LegacyFixtureDependencies.captureOwner(app.container, connection, api)
        val intent = owner.envelope(NavigationTarget(NavigationTargetKind.SERVER_SETTINGS))
            .putOn(Intent(context, SettingsActivity::class.java))
        val controller = Robolectric.buildActivity(SettingsActivity::class.java, intent).create().start().resume()
        val fixture = SavedSettingsFixture(app, owner, controller)
        fixtures += fixture
        if (awaitDevices) {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (controller.get().findViewById<View>(R.id.settings_devices_list) == null && System.nanoTime() < deadline) {
                shadowOf(controller.get().mainLooper).idle()
                Thread.sleep(5)
            }
            check(controller.get().findViewById<View>(R.id.settings_devices_list) != null) {
                "The real saved Settings lane did not finish its controlled devices response"
            }
        }
        return fixture
    }

    private fun settingsApi(
        devices: List<com.lateapex.collie.network.DeviceRecord>,
        fonts: List<OperatorFontRow> = emptyList(),
    ): CollieApi = object : CollieApi by CollieApiClient(
        okhttp3.OkHttpClient(), kotlinx.serialization.json.Json { ignoreUnknownKeys = true },
    ) {
        override suspend fun config(connection: Connection, scope: Scope): ApiResult<BridgeConfigResponse> =
            ApiResult.Success(BridgeConfigResponse(operatorFonts = fonts), 200)
        override suspend fun snapshot(connection: Connection, scope: Scope): ApiResult<SnapshotResponse> = ApiResult.Success(
            SnapshotResponse("connected", agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(),
                tabs = emptyList(), ts = 1), 200,
        )
        override suspend fun health(connection: Connection): ApiResult<HealthResponse> =
            ApiResult.Success(HealthResponse(true, "1.21.0", false, "solo"), 200)
        override suspend fun devices(connection: Connection): ApiResult<DevicesResponse> = ApiResult.Success(
            DevicesResponse(enforced = true, current = devices.firstOrNull { it.current }?.label, devices = devices), 200,
        )
        override suspend fun notificationPreferences(connection: Connection): ApiResult<NotifyPreferences> =
            ApiResult.Failure(ApiFailure.Protocol("Settings UI fixture did not declare notification preferences"))
        override suspend fun cacheWatchList(connection: Connection): ApiResult<CacheWatchListResponse> =
            ApiResult.Failure(ApiFailure.Protocol("Settings UI fixture did not declare cache watch rows"))
        override suspend fun updateState(connection: Connection): ApiResult<UpdateCheckResponse> =
            ApiResult.Failure(ApiFailure.Protocol("Settings UI fixture did not declare update state"))
        override suspend fun crew(connection: Connection): ApiResult<CrewStatusResponse> =
            ApiResult.Failure(ApiFailure.Protocol("Settings UI fixture did not declare Crew status"))
    }

    private fun device(label: String, current: Boolean) = com.lateapex.collie.network.DeviceRecord(
        label = label,
        createdAt = 0,
        lastSeenAt = 0,
        current = current,
    )

    private fun allText(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { allText(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun firstImage(view: View): ImageView? {
        if (view is ImageView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                firstImage(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }
}
