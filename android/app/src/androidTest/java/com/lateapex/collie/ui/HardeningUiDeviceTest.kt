package com.lateapex.collie.ui

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.CollieApi
import com.lateapex.collie.network.CrewMember
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Device-side layout checks use local fixtures only and never contact an operator's server. */
@RunWith(AndroidJUnit4::class)
class HardeningUiDeviceTest {
    private val app = ApplicationProvider.getApplicationContext<CollieApplication>()

    @Test
    fun paneDraftSurvivesRealOrientationChange() {
        val paneId = "hardening-rotation-fixture"
        NativeInstrumentationGuard.requireOwnedHttpsFixture(app)
        val fixtureOrigin = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureOrigin"))
        val connection = Connection(CollieOrigin(fixtureOrigin.trimEnd('/') + "/"), "rotation fixture", "fixture-only")
        NativeSavedOwnerFixture.create(app, connection, noNetworkApi()).use { fixture ->
            val address = PaneAddress(Scope(), paneId)
            var draftCustody: com.lateapex.collie.data.LocalDraftCustody? = null
            val intent = Intent(app, PaneActivity::class.java)
                .putExtra(PaneActivity.EXTRA_PANE_ID, paneId)
                .putExtra(PaneActivity.EXTRA_AGENT, "shell")
                .putExtra(PaneActivity.EXTRA_FRESH_PANE, true)
            fixture.envelope(NavigationTarget(NavigationTargetKind.PANE, subjectId = paneId)).putOn(intent)
            var originalOrientation = app.resources.configuration.orientation
            try {
                ActivityScenario.launch<PaneActivity>(intent).use { scenario ->
                    try {
                        scenario.onActivity { activity ->
                            originalOrientation = activity.resources.configuration.orientation
                            val repository = fixture.repositoryFor(activity)
                            draftCustody = requireNotNull(repository.localDraftCustody(address))
                            activity.findViewById<EditText>(R.id.reply_input).setText("rotation-safe local draft")
                        }
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()

                        val targetOrientation = if (originalOrientation == Configuration.ORIENTATION_LANDSCAPE) {
                            Configuration.ORIENTATION_PORTRAIT
                        } else {
                            Configuration.ORIENTATION_LANDSCAPE
                        }
                        scenario.onActivity { activity ->
                            activity.requestedOrientation = requestedOrientation(targetOrientation)
                        }
                        awaitOrientation(scenario, targetOrientation)
                        scenario.onActivity { activity ->
                            assertEquals(
                                "rotation-safe local draft",
                                activity.findViewById<EditText>(R.id.reply_input).text.toString(),
                            )
                        }
                        val custody = requireNotNull(draftCustody)
                        assertEquals(
                            "rotation-safe local draft",
                            NativePreferences(app).paneDraft(custody.key, custody.owner, custody.scope, custody.localIdentity),
                        )
                    } finally {
                        scenario.onActivity { activity ->
                            activity.requestedOrientation = requestedOrientation(originalOrientation)
                        }
                        awaitOrientation(scenario, originalOrientation)
                    }
                }
            } finally {
                draftCustody?.let { custody ->
                    NativePreferences(app).savePaneDraft(custody.key, "", custody.owner, custody.scope, custody.localIdentity)
                }
            }
        }
    }

    @Test
    fun settingsDraftControlsRemainTouchReachableAtTwoHundredPercentSystemFont() {
        val fontScale = app.resources.configuration.fontScale
        assertTrue(
            "Run this case with the emulator font scale set to 200% (was $fontScale)",
            fontScale >= 1.9f,
        )

        val preferences = NativePreferences(app)
        val originalDraftSize = preferences.draftFontSize
        val testDraftSize = 14
        try {
            preferences.draftFontSize = testDraftSize
            ActivityScenario.launch(SettingsActivity::class.java).use {
                onView(withId(R.id.settings_draft_size_increase))
                    .perform(scrollTo())
                    .check(matches(isDisplayed()))
                    .perform(click())
                assertEquals(testDraftSize + 1, preferences.draftFontSize)
                onView(withId(R.id.settings_draft_size_decrease))
                    .perform(scrollTo())
                    .check(matches(isDisplayed()))
                    .perform(click())
                assertEquals(testDraftSize, preferences.draftFontSize)
            }
        } finally {
            preferences.draftFontSize = originalDraftSize
        }
    }

    @Test
    fun setupActionsKeepFullLabelsVisibleAtTwoHundredPercentSystemFont() {
        val fontScale = app.resources.configuration.fontScale
        assertTrue(
            "Run this case with the emulator font scale set to 200% (was $fontScale)",
            fontScale >= 1.9f,
        )

        ActivityScenario.launch<ServerPairingActivity>(
            ServerPairingActivity.addIntent(app, originalNavigationRevision = 1L),
        ).use { scenario ->
                val displayWidthDp = scenarioActivityWidthDp(scenario)
                val actions = listOf(
                    "submit" to R.string.server_pairing_submit,
                    "cancel" to R.string.server_pairing_cancel,
                )
                actions.forEach { (tag, labelId) ->
                    val action = onView(withTagValue(org.hamcrest.Matchers.equalTo(tag)))
                    action.perform(scrollTo()).check(matches(isDisplayed()))
                    scenario.onActivity { activity ->
                        val button = activity.window.decorView.findViewWithTag<TextView>(tag)
                        val textLayout = requireNotNull(button.layout) { "button text must be laid out" }
                        val ellipsisCount = (0 until textLayout.lineCount).sumOf(textLayout::getEllipsisCount)
                        val expectedLabel = activity.getString(labelId)

                        assertEquals(
                            "the visible button text must remain complete",
                            expectedLabel,
                            button.text.toString(),
                        )
                        assertEquals("button label must not be ellipsized", 0, ellipsisCount)
                        assertTrue(
                            "button height must include all text lines and vertical padding at $displayWidthDp dp",
                            button.height >= textLayout.height + button.compoundPaddingTop +
                                button.compoundPaddingBottom,
                        )
                        assertTrue(
                            "the setup action keeps a 48 dp minimum touch target",
                            button.minimumHeight >= 48f * button.resources.displayMetrics.density,
                        )
                        assertTrue("setup action remains enabled and touchable", button.isEnabled && button.isClickable)
                        val textWidthPx = button.paint.measureText(expectedLabel)
                        val usableWidthPx = button.width - button.compoundPaddingLeft - button.compoundPaddingRight
                        if (displayWidthDp <= 360f && textWidthPx > usableWidthPx) {
                            assertTrue(
                                "a label wider than its usable control width should wrap completely",
                                textLayout.lineCount >= 2,
                            )
                        }

                        val visibleBounds = Rect()
                        assertTrue(
                            "scrolling should place the full control on screen",
                            button.getGlobalVisibleRect(visibleBounds),
                        )
                        assertTrue("visible button area must be non-empty", visibleBounds.height() >= button.height)
                    }
                }
        }
    }

    @Test
    fun scaledPackFormationDrawsAndUsesShiftedTouchAndAccessibilityBounds() {
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val configuration = Configuration(activity.resources.configuration).apply { fontScale = 2f }
                    val context = activity.createConfigurationContext(configuration)
                    val members = listOf(member("lead", lead = true), member("deputy")) +
                        (1..6).map { member("peer-$it") }
                    val blocked = members.associate { it.id to 3 }
                    val view = PackFormationView(context)
                    var selected: CrewMember? = null
                    view.submit(members, "deputy", blocked, onSelected = { selected = it })

                    val widthPx = (240f * context.resources.displayMetrics.density).toInt()
                    val content = activity.findViewById<ViewGroup>(android.R.id.content)
                    content.addView(
                        view,
                        ViewGroup.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT),
                    )
                    view.measure(
                        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    )
                    view.layout(0, 0, view.measuredWidth, view.measuredHeight)

                    val canonical = PackFormationLayout.nodes(members, "deputy").associateBy { it.member.id }
                    val laidOut = view.laidOutNodes.associateBy { it.member.id }
                    assertTrue(
                        "role/count badges at 200% should expand overlapping rows",
                        laidOut.getValue("deputy").y > canonical.getValue("deputy").y,
                    )
                    assertTrue("the adjusted formation must extend below canonical content", view.measuredHeight > 0)

                    val bitmap = Bitmap.createBitmap(view.measuredWidth, view.measuredHeight, Bitmap.Config.ARGB_8888)
                    try {
                        view.draw(Canvas(bitmap))

                        val provider = view.accessibilityNodeProvider
                        assertNotNull("attached formation should expose a platform virtual-node provider", provider)
                        val nodeInfo = requireNotNull(provider).createAccessibilityNodeInfo(0)
                        assertNotNull("platform provider should resolve the lead virtual node", nodeInfo)
                        assertEquals(
                            activity.getString(
                                R.string.pack_node_accessibility,
                                "Fixture lead",
                                activity.getString(R.string.pack_role_lead),
                                activity.getString(R.string.health_reachable),
                            ),
                            requireNotNull(nodeInfo).contentDescription.toString(),
                        )
                        val bounds = Rect()
                        requireNotNull(nodeInfo).getBoundsInParent(bounds)
                        val canvasScale = widthPx / PackFormationLayout.VIEW_WIDTH
                        assertTrue(
                            "virtual node bounds should include the badge top inset",
                            bounds.exactCenterY() / canvasScale > laidOut.getValue("lead").y,
                        )
                        val leadPixel = bitmap.getPixel(bounds.centerX(), bounds.centerY())
                        assertTrue("drawn lead node should occupy the accessibility center", (leadPixel ushr 24) > 0)

                        assertTrue(
                            "the lead accessibility node should activate through its click action",
                            requireNotNull(provider).performAction(
                                0,
                                android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK,
                                null,
                            ),
                        )
                        assertEquals("accessibility click should select the lead", "lead", selected?.id)
                        selected = null

                        val event = MotionEvent.obtain(
                            SystemClock.uptimeMillis(),
                            SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_UP,
                            bounds.exactCenterX(),
                            bounds.exactCenterY(),
                            0,
                        )
                        try {
                            assertTrue(view.onTouchEvent(event))
                        } finally {
                            event.recycle()
                        }
                        assertEquals("lead", selected?.id)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
    }

    private fun awaitOrientation(scenario: ActivityScenario<PaneActivity>, expected: Int) {
        val deadline = SystemClock.uptimeMillis() + 8_000
        var actual = Configuration.ORIENTATION_UNDEFINED
        while (actual != expected && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { actual = it.resources.configuration.orientation }
            if (actual != expected) SystemClock.sleep(100)
        }
        assertEquals("activity did not reach requested orientation", expected, actual)
    }

    private fun scenarioActivityWidthDp(scenario: ActivityScenario<ServerPairingActivity>): Float {
        var widthDp = 0f
        scenario.onActivity { activity ->
            widthDp = activity.resources.displayMetrics.widthPixels / activity.resources.displayMetrics.density
        }
        return widthDp
    }

    private fun requestedOrientation(configurationOrientation: Int): Int =
        if (configurationOrientation == Configuration.ORIENTATION_LANDSCAPE) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }

    private fun noNetworkApi(): CollieApi = java.lang.reflect.Proxy.newProxyInstance(
        CollieApi::class.java.classLoader,
        arrayOf(CollieApi::class.java),
    ) { _, method, _ ->
        if (method.declaringClass == Any::class.java) null
        else ApiResult.Failure(ApiFailure.Network("instrumentation fixture disables network"))
    } as CollieApi

    private fun member(id: String, lead: Boolean = false) = CrewMember(
        id = id,
        name = "Fixture $id",
        isLead = lead,
        health = "reachable",
        lastSeenAt = 1,
        secretBehind = false,
        provisional = false,
    )

}
