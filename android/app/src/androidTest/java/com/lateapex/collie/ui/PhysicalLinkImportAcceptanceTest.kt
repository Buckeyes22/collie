package com.lateapex.collie.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.ViewModelProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.lateapex.collie.BuildConfig
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.OriginValidator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.After
import org.junit.runner.RunWith

/** Real native import surfaces only. Every phase is opt-in and remains read-only until explicit Continue. */
@RunWith(AndroidJUnit4::class)
class PhysicalLinkImportAcceptanceTest {
    @get:org.junit.Rule val physicalOwnerRule = PhysicalFixturePaths.ownerRule()

    private var settingsScenario: ActivityScenario<SettingsActivity>? = null

    @After fun closeOwnedSettingsScenario() {
        settingsScenario?.close()
        settingsScenario = null
    }

    @Test
    fun pasteShareOrQrNavigationRequiresContinueAndReadsTheExactPane() {
        val args = InstrumentationRegistry.getArguments()
        val phase = required(args, "phase")
        assertTrue("Import phase must be paste, share, qr, or pairing", phase in ALL_PHASES)
        assumeTrue("Pairing phase is exercised by the separate native pairing test", phase in NAVIGATION_PHASES)
        val (app, original, origin) = pairedFixture(args)
        val owner = PhysicalFixturePaths.captureOwner(app, origin.value)
        val paneId = required(args, "livePaneId").also(::boundedId)
        val scope = Scope(
            host = args.getString("liveHost")?.trim()?.takeIf(String::isNotEmpty),
            session = args.getString("liveSession")?.trim()?.takeIf(String::isNotEmpty),
        )
        val useHistory = args.getString("useHistory")?.let { raw ->
            raw.toBooleanStrictOrNull() ?: error("useHistory must be exactly true or false when supplied")
        } ?: false
        args.getString("operatorPair")?.let { raw ->
            check(raw.toBooleanStrictOrNull() != null) { "operatorPair must be exactly true or false when supplied" }
        }
        if (phase == "qr") boundedQrName(required(args, "qrFileName"))
        val repository = PhysicalFixturePaths.repository(app)
        val priorScope = repository.selectedScope.value
        val priorSubject = repository.readContext()?.key?.subjectIdentity
        val url = navigationUrl(origin, paneId, scope, useHistory)
        val originalActor = requireNotNull(repository.readContext(scope, paneId))
        assertTrue("The exact original profile actor is current before import", repository.isCurrent(originalActor))
        try {
            when (phase) {
                "share" -> {
                    PhysicalFixturePaths.assertOwnerCurrent(app, owner)
                    app.startActivity(Intent(Intent.ACTION_SEND).apply {
                        setClass(app, OpenLinkActivity::class.java)
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, url)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                }
                else -> {
                    openNativeSettingsImport(app, owner, scope)
                    when (phase) {
                        "paste" -> pasteAndReview(url)
                        "qr" -> chooseAndReviewQr(required(args, "qrFileName"))
                    }
                }
            }

            val preview = awaitResumed<LinkImportActivity>("native link preview")
            awaitPreviewReady(preview)
            assertSame("The same installed connection remains in place before Continue", original,
                PhysicalFixturePaths.connectionStore(app).connection.value)
            PhysicalFixturePaths.assertOwnerCurrent(app, owner)
            assertTrue("The original read actor remains current before Continue", repository.isCurrent(originalActor))
            assertEquals("The preview is the only foreground destination before explicit Continue",
                LinkImportActivity::class.java, resumedActivity()!!::class.java)

            onView(withId(R.id.link_import_continue)).check(matches(isDisplayed())).perform(click())
            val destination = if (useHistory) awaitResumed<HistoryActivity>("native imported history")
                else awaitResumed<PaneActivity>("native imported pane")
            assertSame("Navigation import preserves the original paired profile", original,
                PhysicalFixturePaths.connectionStore(app).connection.value)
            assertEquals("The installed profile retains the exact imported HTTPS origin", origin,
                PhysicalFixturePaths.connectionStore(app).connection.value?.origin)

            val expectedActor = requireNotNull(repository.readContext(scope, paneId))
            assertTrue("The destination gets a fresh current actor for the exact imported pane", repository.isCurrent(expectedActor))
            val snapshot = runBlocking { repository.snapshot(scope, expectedActor) }
            assertTrue("The destination validates through a genuine mounted snapshot read", snapshot is ApiResult.Success)
            assertTrue("The current pane actor survives the genuine snapshot read", repository.isCurrent(expectedActor))
            val liveSnapshot = (snapshot as ApiResult.Success).value
            val panes = liveSnapshot.agents + liveSnapshot.shellPanes
            assertNotNull("The exact imported pane is present in the server snapshot",
                panes.singleOrNull { it.paneId == paneId && it.host == scope.host && it.session == scope.session })
            assertEquals("Native navigation retains the exact pane ID", paneId,
                destination.intent.getStringExtra(PaneActivity.EXTRA_PANE_ID))
            assertEquals("Native navigation retains the exact host scope", scope.host,
                destination.intent.getStringExtra(PaneActivity.EXTRA_HOST))
            assertEquals("Native navigation retains the exact session scope", scope.session,
                destination.intent.getStringExtra(PaneActivity.EXTRA_SESSION))
            assertNull("The destination receives no raw imported URL", destination.intent.data)
            assertFalse("The destination intent contains no imported URL text",
                destination.intent.extras?.toString()?.contains(url) == true)

            if (useHistory) {
                val history = destination as HistoryActivity
                val acceptedActor = requireNotNull(PhysicalFixturePaths.existingAcceptedActor(history, "custodyActor"))
                PhysicalFixturePaths.assertActivityOwner(history, owner,
                    NavigationTarget(NavigationTargetKind.HISTORY, scope, subjectId = paneId), acceptedActor)
                awaitHistoryRendered(history)
                val result = runBlocking { repository.history(PaneAddress(scope, paneId), expectedContext = expectedActor) }
                assertTrue("History destination is backed by a genuine same-actor history read", result is ApiResult.Success)
                assertTrue("The imported history actor remains current", repository.isCurrent(expectedActor))
            } else {
                val pane = destination as PaneActivity
                awaitImportedPaneRendered(pane, owner, scope, paneId)
                val paneActor = requireNotNull(PhysicalFixturePaths.existingViewModel(pane, PaneViewModel::class.java).state.value.paneReadContext)
                PhysicalFixturePaths.assertActivityOwner(pane, owner,
                    NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = paneId), paneActor)
            }
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                repository.selectSubject(priorScope, priorSubject)
                resumedActivity()?.takeIf { it is PaneActivity || it is HistoryActivity }?.finish()
            }
        }
        assertSame("Read/navigation import never writes the connection profile", original,
            PhysicalFixturePaths.connectionStore(app).connection.value)
        assertEquals("The captured saved owner retains the exact imported origin", origin.value, owner.origin)
        PhysicalFixturePaths.assertOwnerCurrent(app, owner)
    }

    @Test
    fun qrPairingImportOnlyPairsAfterExplicitOperatorAction() {
        val args = InstrumentationRegistry.getArguments()
        val phase = required(args, "phase")
        assertTrue("Import phase must be paste, share, qr, or pairing", phase in ALL_PHASES)
        assumeTrue("This test covers only the pairing phase", phase == "pairing")
        val originText = required(args, "liveOrigin")
        val origin = OriginValidator().requireValid(originText)
        assertEquals("Pairing QR acceptance is pinned to the controlled completion mount", REQUIRED_ORIGIN, origin.value)
        val code = required(args, "pairingCode")
        val qrFileName = boundedQrName(required(args, "qrFileName"))
        args.getString("useHistory")?.let { raw ->
            check(raw.toBooleanStrictOrNull() != null) { "useHistory must be exactly true or false when supplied" }
        }
        val operatorPair = args.getString("operatorPair")?.let { raw ->
            raw.toBooleanStrictOrNull() ?: error("operatorPair must be exactly true or false when supplied")
        } ?: false
        val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as CollieApplication
        assertTrue("Pairing acceptance uses the isolated disposable app", BuildConfig.APPLICATION_ID.endsWith(".completiontest"))
        val registryBeforePreview = app.container.serverRegistry.capture()
        val navigationBeforePreview = app.container.dashboardNavigation.capture()
        assertTrue("Pairing Add preview starts with no saved server identity", registryBeforePreview.records.isEmpty())
        assertTrue("The isolated Add namespace must have ready inert navigation", navigationBeforePreview.revision >= 1)
        fun assertEmptyRegistryUnchanged() {
            val current = app.container.serverRegistry.capture()
            assertEquals("Pairing preview cannot create a server identity", registryBeforePreview, current)
            assertTrue(current.records.isEmpty())
            assertEquals("Preview and form preparation cannot select or mutate a saved server", navigationBeforePreview,
                app.container.dashboardNavigation.capture())
        }

        openNativeSettingsImport(app, null, Scope())
        chooseAndReviewQr(qrFileName)
        val preview = awaitResumed<LinkImportActivity>("safe QR pairing preview")
        awaitPreviewReady(preview)
        assertEmptyRegistryUnchanged()
        assertSame("Pairing QR preview remains the foreground screen before explicit Continue", preview, resumedActivity())
        assertFalse("Pairing QR preview does not expose the one-time code",
            preview.findViewById<TextView>(R.id.link_import_status).text.toString().contains(code))
        onView(withId(R.id.link_import_continue)).perform(click())

        // The shipping import parent transfers a one-shot private continuation to isolated Add.
        // An empty registry has no saved repository, credential projection or backend actor.
        val pairing = awaitResumed<ServerPairingActivity>("confirmed isolated native Add prefill")
        val formDeadline = SystemClock.uptimeMillis() + 15_000
        var formReady = false
        while (!formReady && SystemClock.uptimeMillis() < formDeadline) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                formReady = listOf("server-name", "server-origin", "device-label", "pairing-code", "submit")
                    .all { tag -> runCatching { pairingControl(pairing.window.decorView, tag).isShown }.getOrDefault(false) }
            }
            if (!formReady) SystemClock.sleep(50)
        }
        assertTrue("Confirmed QR opens the real native isolated Add controls", formReady)
        val originField = pairingControl(pairing.window.decorView, "server-origin") as EditText
        val codeField = pairingControl(pairing.window.decorView, "pairing-code") as EditText
        assertEmptyRegistryUnchanged()
        assertEquals("The reviewed import prefills the exact mounted origin", origin.value, originField.text.toString())
        assertTrue("Continue puts the one-time code only in the actual native Add code field", codeField.text.toString() == code)
        assertFalse("The native Add Intent does not retain the private code", pairing.intent.extras?.toString()?.contains(code) == true)
        assertFalse("Imported one-time code is excluded from Android view state saving", codeField.isSaveEnabled)
        val savedState = Bundle()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(pairing, savedState)
        }
        assertFalse("Saved native Add state contains no private imported code", savedState.toString().contains(code))
        assertEmptyRegistryUnchanged()
        assertSame("The real Add form waits for an explicit native Pair action", pairing, resumedActivity())

        if (operatorPair) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                (pairingControl(pairing.window.decorView, "server-name") as EditText).setText("Completion acceptance")
                (pairingControl(pairing.window.decorView, "device-label") as EditText).setText("completion Pixel")
            }
            assertEmptyRegistryUnchanged()
            assertEquals("Immediately before Pair the reviewed exact origin remains bound", origin.value, originField.text.toString())
            assertTrue("Immediately before Pair the exact code remains in native memory only", codeField.text.toString() == code)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val submit = pairingControl(pairing.window.decorView, "submit")
                assertTrue("Submit uses the enabled visible native isolated Pair control", submit.isShown && submit.isEnabled && submit.performClick())
            }
            var actualSaved: com.lateapex.collie.data.PairingSaveResult.Saved? = null
            val saveDeadline = SystemClock.uptimeMillis() + 30_000
            while (actualSaved == null && SystemClock.uptimeMillis() < saveDeadline) {
                InstrumentationRegistry.getInstrumentation().runOnMainSync { actualSaved = existingImportedPairingSave(pairing) }
                if (actualSaved == null) SystemClock.sleep(100)
            }
            val result = requireNotNull(actualSaved) { "The real native Add must return its original committed save result" }
            val record = requireNotNull(app.container.serverRegistry.find(result.serverId))
            assertEquals("Exactly the actually returned Add identity is committed", listOf(result.serverId),
                app.container.serverRegistry.capture().records.map { it.serverId })
            assertEquals("The actual native Add result retains its committed credential incarnation", result.credentialIncarnation, record.credentialIncarnationId)
            assertEquals("The actual returned saved ID is bound to the exact reviewed mounted origin", origin, record.normalizedBaseUrl)
            assertTrue("Explicit native Pair creates actual paired authority only at that exact row", record.activeConnection?.isPaired == true)
            val owner = PhysicalFixturePaths.Owner(result.serverId, result.credentialIncarnation, origin.value)
            PhysicalFixturePaths.assertOwnerCurrent(app, owner)
            // Local commit precedes asynchronous verification. Retain this exact accepted save
            // while the shipping controller finishes verification and publishes its result/Done UI.
            var doneReady = false
            while (!doneReady && SystemClock.uptimeMillis() < saveDeadline) {
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    assertSame("Verification cannot replace the original accepted Add save", result, existingImportedPairingSave(pairing))
                    val done = pairingControl(pairing.window.decorView, "cancel") as TextView
                    doneReady = done.isShown && done.isEnabled && done.text.toString() == pairing.getString(R.string.server_pairing_done)
                }
                if (!doneReady) SystemClock.sleep(100)
            }
            assertTrue("Native verification must publish the original save result and visible enabled Done within the original deadline", doneReady)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                assertSame("The exact accepted save remains original immediately before Done", result, existingImportedPairingSave(pairing))
                val done = pairingControl(pairing.window.decorView, "cancel") as TextView
                assertEquals("Successful imported Add exposes its native Done action", pairing.getString(R.string.server_pairing_done), done.text.toString())
                assertTrue("Native Done returns the actual saved result to its original import parent", done.isShown && done.isEnabled && done.performClick())
            }
            var returnedDashboard: DashboardActivity? = null
            val returnDeadline = SystemClock.uptimeMillis() + 30_000
            while (returnedDashboard == null && SystemClock.uptimeMillis() < returnDeadline) {
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val dashboard = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<DashboardActivity>().singleOrNull()
                    if (dashboard != null && dashboard.intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION)) {
                        val destination = PhysicalFixturePaths.existingActivityDestination(dashboard)
                        val state = PhysicalFixturePaths.existingViewModel(dashboard, MainViewModel::class.java).state.value
                        val actor = state.originalReadContext
                        if (destination.serverId == result.serverId && destination.credentialIncarnation == result.credentialIncarnation &&
                            state.snapshot != null && state.savedCopy == null && actor != null) {
                            PhysicalFixturePaths.assertActivityOwner(dashboard, owner, NavigationTarget(NavigationTargetKind.SERVER_HOME), actor)
                            returnedDashboard = dashboard
                        }
                    }
                }
                if (returnedDashboard == null) SystemClock.sleep(100)
            }
            assertNotNull("The real returned Add result opens the exact saved server's live native Dashboard", returnedDashboard)
        } else {
            assertEmptyRegistryUnchanged()
            assertSame("Without operatorPair=true the imported code remains unsubmitted on the actual native Add form", pairing, resumedActivity())
        }
    }

    private fun pairingControl(root: View, tag: String): View {
        if (root.tag == tag) return root
        if (root is android.view.ViewGroup) for (index in 0 until root.childCount) {
            runCatching { pairingControl(root.getChildAt(index), tag) }.getOrNull()?.let { return it }
        }
        error("The real native imported Add control is absent")
    }

    /** Observe the actual accepted save callback; never manufacture an Android result or choose a row. */
    private fun existingImportedPairingSave(activity: ServerPairingActivity): com.lateapex.collie.data.PairingSaveResult.Saved? {
        val admissionField = ServerPairingActivity::class.java.getDeclaredField("savedAdmission").apply { isAccessible = true }
        val admission = admissionField.get(activity) ?: return null
        val savedField = admission.javaClass.getDeclaredField("saved").apply { isAccessible = true }
        return savedField.get(admission) as? com.lateapex.collie.data.PairingSaveResult.Saved
    }

    private fun pairedFixture(args: android.os.Bundle): Triple<CollieApplication, Connection, com.lateapex.collie.domain.CollieOrigin> {
        val originText = required(args, "liveOrigin")
        val expectedOrigin = OriginValidator().requireValid(originText)
        assertEquals("Navigation imports are pinned to the controlled completion mount", REQUIRED_ORIGIN, expectedOrigin.value)
        val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as CollieApplication
        assertTrue("Acceptance requires the isolated disposable app", BuildConfig.APPLICATION_ID.endsWith(".completiontest"))
        val active = PhysicalFixturePaths.connectionStore(app).connection.value
        assertTrue("Navigation acceptance requires the already-paired disposable profile", active?.isPaired == true)
        val original = requireNotNull(active)
        assertEquals("The existing profile must match the exact supplied HTTPS origin", expectedOrigin, original.origin)
        return Triple(app, original, expectedOrigin)
    }

    private fun openNativeSettingsImport(app: CollieApplication, owner: PhysicalFixturePaths.Owner?, scope: Scope) {
        val settingsIntent = if (owner == null) Intent(app, SettingsActivity::class.java) else PhysicalFixturePaths.ownedIntent(
            Intent(app, SettingsActivity::class.java), owner, NavigationTarget(NavigationTargetKind.SERVER_SETTINGS, scope))
        settingsScenario = ActivityScenario.launch(settingsIntent)
        settingsScenario?.onActivity { activity -> owner?.let { PhysicalFixturePaths.assertActivityOwner(activity, it,
            NavigationTarget(NavigationTargetKind.SERVER_SETTINGS, scope), null) } }
        awaitResumed<SettingsActivity>("native Settings screen")
        if (owner != null) {
            val deadline = SystemClock.uptimeMillis() + 15_000
            var admitted = false
            while (!admitted && SystemClock.uptimeMillis() < deadline) {
                settingsScenario?.onActivity { activity ->
                    val accepted = PhysicalFixturePaths.existingSettingsAcceptedActor(activity)
                    if (accepted != null) {
                        PhysicalFixturePaths.assertActivityOwner(activity, owner,
                            NavigationTarget(NavigationTargetKind.SERVER_SETTINGS, scope), accepted)
                        admitted = true
                    }
                }
                if (!admitted) SystemClock.sleep(100)
            }
            assertTrue("The exact server Settings screen must retain its accepted current actor", admitted)
        }
        onView(withId(R.id.settings_import_link)).perform(scrollTo(), click())
        awaitResumed<LinkImportActivity>("native Settings import screen")
    }

    private fun pasteAndReview(url: String) {
        onView(withId(R.id.link_import_input)).perform(replaceText(url), closeSoftKeyboard())
        onView(withId(R.id.link_import_review)).perform(click())
    }

    private fun chooseAndReviewQr(fileName: String) {
        boundedQrName(fileName)
        onView(withId(R.id.link_import_qr)).perform(click())
        val deadline = SystemClock.uptimeMillis() + 15_000L
        check(openTaskDownloadsInSystemPicker(deadline)) {
            "Actual DocumentsUI did not settle in the exact task-owned Downloads directory"
        }
        check(selectExactQrFileInSystemPicker(fileName, deadline)) {
            "The exact supplied QR file was not visible on the first Downloads page or could not be touched safely"
        }
    }

    /** Select Downloads only through the actual roots ListView, then await the closed drawer. */
    private fun openTaskDownloadsInSystemPicker(deadline: Long): Boolean {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        var rootsToggleTouched = false
        var downloadsRootTouched = false
        while (SystemClock.uptimeMillis() < deadline) {
            val root = automation.rootInActiveWindow
            if (root != null) try {
                val packageName = root.packageName?.toString()
                if (packageName !in DOCUMENT_PACKAGES) {
                    SystemClock.sleep(100)
                    continue
                }
                if (isDownloadsDirectory(root, packageName!!)) return true
                val roots = root.findAccessibilityNodeInfosByViewId("$packageName:id/roots_list")
                val drawerOpen = try { roots.any { it.packageName?.toString() == packageName && it.isVisibleToUser && it.isEnabled } }
                finally { roots.forEach { it.recycle() } }
                if (drawerOpen) {
                    if (!downloadsRootTouched && selectDownloadsRoot(root, packageName, deadline)) downloadsRootTouched = true
                } else if (!rootsToggleTouched) {
                    val toggle = findVisibleDescription(root, packageName, setOf("Show roots", "Open navigation drawer"))
                    if (toggle != null) try {
                        rootsToggleTouched = tapStableDocumentNode(root, toggle, packageName, deadline)
                    } finally { toggle.recycle() }
                }
            } finally { root.recycle() }
            SystemClock.sleep(100)
        }
        return false
    }

    private fun selectDownloadsRoot(root: AccessibilityNodeInfo, packageName: String, deadline: Long): Boolean {
        val lists = root.findAccessibilityNodeInfosByViewId("$packageName:id/roots_list")
        try {
            val list = lists.singleOrNull { it.packageName?.toString() == packageName &&
                it.viewIdResourceName == "$packageName:id/roots_list" &&
                it.className?.toString() == "android.widget.ListView" && it.isVisibleToUser && it.isEnabled } ?: return false
            val labels = list.findAccessibilityNodeInfosByText("Downloads")
            try {
                val label = labels.singleOrNull { it.packageName?.toString() == packageName &&
                    it.text?.toString() == "Downloads" && it.isVisibleToUser && it.isEnabled } ?: return false
                val beforeList = Rect().also(list::getBoundsInScreen)
                val beforeLabel = Rect().also(label::getBoundsInScreen)
                if (!awaitDocumentsIdle(deadline) || !list.refresh() || !label.refresh() ||
                    !list.isVisibleToUser || !list.isEnabled || list.packageName?.toString() != packageName ||
                    list.viewIdResourceName != "$packageName:id/roots_list" || list.className?.toString() != "android.widget.ListView" ||
                    !label.isVisibleToUser || !label.isEnabled || label.packageName?.toString() != packageName ||
                    label.text?.toString() != "Downloads" || beforeList != Rect().also(list::getBoundsInScreen) ||
                    beforeLabel != Rect().also(label::getBoundsInScreen)) return false
                val active = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return false
                try {
                    if (active.packageName?.toString() != packageName || active.windowId != label.windowId || list.windowId != label.windowId) return false
                    val labelBounds = Rect().also(label::getBoundsInScreen)
                    val listBounds = Rect().also(list::getBoundsInScreen)
                    val windowBounds = Rect().also(active::getBoundsInScreen)
                    if (labelBounds.isEmpty || !listBounds.contains(labelBounds) || !windowBounds.contains(labelBounds)) return false
                    return injectNormalTouch(active, labelBounds.centerX(), labelBounds.centerY())
                } finally { active.recycle() }
            } finally { labels.forEach { it.recycle() } }
        } finally { lists.forEach { it.recycle() } }
    }

    /** A root request is complete only when dir_list is visible and roots_list is gone. */
    private fun isDownloadsDirectory(root: AccessibilityNodeInfo, packageName: String): Boolean {
        if (packageName !in DOCUMENT_PACKAGES || root.packageName?.toString() != packageName) return false
        fun visible(id: String): Boolean {
            val nodes = root.findAccessibilityNodeInfosByViewId("$packageName:id/$id")
            return try { nodes.any { it.packageName?.toString() == packageName && it.isVisibleToUser } }
            finally { nodes.forEach { it.recycle() } }
        }
        if (visible("roots_list") || !visible("dir_list")) return false
        val titles = root.findAccessibilityNodeInfosByText("Downloads")
        return try { titles.any { it.packageName?.toString() == packageName && it.isVisibleToUser && it.text?.toString() == "Downloads" } }
        finally { titles.forEach { it.recycle() } }
    }

    /** Never scroll: select only the exact task-owned image tile on the first Downloads page. */
    private fun selectExactQrFileInSystemPicker(fileName: String, deadline: Long): Boolean {
        if (!fileName.startsWith("cc13-")) return false
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        while (SystemClock.uptimeMillis() < deadline) {
            val root = automation.rootInActiveWindow
            if (root != null) try {
                val packageName = root.packageName?.toString()
                if (packageName !in DOCUMENT_PACKAGES || !isDownloadsDirectory(root, packageName!!)) {
                    SystemClock.sleep(100)
                    continue
                }
                val grids = root.findAccessibilityNodeInfosByViewId("$packageName:id/dir_list")
                try {
                    val grid = grids.singleOrNull { it.packageName?.toString() == packageName &&
                        it.viewIdResourceName == "$packageName:id/dir_list" &&
                        it.className?.toString() in setOf("android.widget.GridView", "androidx.recyclerview.widget.RecyclerView") &&
                        it.isVisibleToUser && it.isEnabled }
                    if (grid == null) { SystemClock.sleep(100); continue }
                    val labels = ownedQrTiles(grid, packageName, fileName)
                    try {
                        // DocumentsUI may expose the same physical tile twice during layout. Distinct
                        // screen bounds still reject separate same-name files as ambiguous targets.
                        val label = labels.distinctBy { Triple(it.windowId, Rect().also(it::getBoundsInScreen), it.contentDescription?.toString()) }.singleOrNull()
                        if (label == null) { SystemClock.sleep(100); continue }
                        val beforeGrid = Rect().also(grid::getBoundsInScreen)
                        val beforeLabel = Rect().also(label::getBoundsInScreen)
                        if (!awaitDocumentsIdle(deadline) || !grid.refresh() || !label.refresh() ||
                            !grid.isVisibleToUser || !grid.isEnabled || grid.packageName?.toString() != packageName ||
                            grid.viewIdResourceName != "$packageName:id/dir_list" || label.packageName?.toString() != packageName ||
                            !isOwnedQrTile(label, packageName, fileName) ||
                            beforeGrid != Rect().also(grid::getBoundsInScreen) || beforeLabel != Rect().also(label::getBoundsInScreen)) return false
                        val active = automation.rootInActiveWindow ?: return false
                        try {
                            if (active.packageName?.toString() != packageName || active.windowId != label.windowId ||
                                grid.windowId != label.windowId || !isDownloadsDirectory(active, packageName)) return false
                            val labelBounds = Rect().also(label::getBoundsInScreen)
                            val gridBounds = Rect().also(grid::getBoundsInScreen)
                            val windowBounds = Rect().also(active::getBoundsInScreen)
                            if (labelBounds.isEmpty || !gridBounds.contains(labelBounds) || !windowBounds.contains(labelBounds)) return false
                            val x = labelBounds.centerX()
                            val y = labelBounds.centerY()
                            if (!labelBounds.contains(x, y) || hasInteractivePreviewAt(active, packageName, x, y)) return false
                            return injectNormalTouch(active, x, y)
                        } finally { active.recycle() }
                    } finally { labels.forEach { it.recycle() } }
                } finally { grids.forEach { it.recycle() } }
            } finally { root.recycle() }
            SystemClock.sleep(100)
        }
        return false
    }

    private fun isOwnedQrTile(node: AccessibilityNodeInfo, packageName: String, fileName: String): Boolean =
        node.packageName?.toString() == packageName && node.isVisibleToUser && node.isEnabled &&
            node.className?.toString() == "android.widget.LinearLayout" &&
            node.contentDescription?.toString()?.substringBefore(", ") == fileName

    private fun ownedQrTiles(root: AccessibilityNodeInfo, packageName: String, fileName: String): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo) {
            if (isOwnedQrTile(node, packageName, fileName)) result += AccessibilityNodeInfo.obtain(node)
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { visit(child) } finally { child.recycle() }
            }
        }
        visit(root)
        return result
    }

    private fun findVisibleDescription(root: AccessibilityNodeInfo, packageName: String, descriptions: Set<String>): AccessibilityNodeInfo? {
        val description = root.contentDescription?.toString()
        if (root.packageName?.toString() == packageName && root.isVisibleToUser && root.isEnabled &&
            description != null && description in descriptions) return AccessibilityNodeInfo.obtain(root)
        for (index in 0 until root.childCount) {
            val child = root.getChild(index) ?: continue
            try { findVisibleDescription(child, packageName, descriptions)?.let { return it } }
            finally { child.recycle() }
        }
        return null
    }

    private fun tapStableDocumentNode(root: AccessibilityNodeInfo, node: AccessibilityNodeInfo, packageName: String, deadline: Long): Boolean {
        if (node.packageName?.toString() != packageName || !node.isVisibleToUser || !node.isEnabled) return false
        val before = Rect().also(node::getBoundsInScreen)
        if (!awaitDocumentsIdle(deadline) || !node.refresh() || !node.isVisibleToUser || !node.isEnabled ||
            node.packageName?.toString() != packageName ||
            node.contentDescription?.toString()?.let { it in setOf("Show roots", "Open navigation drawer") } != true ||
            before != Rect().also(node::getBoundsInScreen)) return false
        val active = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return false
        try {
            if (active.packageName?.toString() != packageName || active.windowId != node.windowId || root.windowId != node.windowId) return false
            val bounds = Rect().also(node::getBoundsInScreen)
            val windowBounds = Rect().also(active::getBoundsInScreen)
            if (bounds.isEmpty || !windowBounds.contains(bounds)) return false
            return injectNormalTouch(active, bounds.centerX(), bounds.centerY())
        } finally { active.recycle() }
    }

    private fun injectNormalTouch(active: AccessibilityNodeInfo, x: Int, y: Int): Boolean {
        if (!Rect().also(active::getBoundsInScreen).contains(x, y)) return false
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downTime = SystemClock.uptimeMillis()
        // Setting SOURCE_TOUCHSCREEN on the short obtain() overload leaves TOOL_TYPE_UNKNOWN.
        // Use the same explicit finger pointer shape as the working native Copy helper.
        val properties = MotionEvent.PointerProperties().apply {
            id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        fun event(action: Int): MotionEvent {
            val coordinates = MotionEvent.PointerCoords().apply {
                this.x = x.toFloat(); this.y = y.toFloat()
                pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f; size = 1f
            }
            return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1,
                arrayOf(properties), arrayOf(coordinates), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        }
        val down = event(MotionEvent.ACTION_DOWN)
        val downAccepted = try {
            assertEquals("Normal DocumentsUI touch uses a finger tool", MotionEvent.TOOL_TYPE_FINGER, down.getToolType(0))
            automation.injectInputEvent(down, true)
        } finally { down.recycle() }
        SystemClock.sleep(50)
        val up = event(MotionEvent.ACTION_UP)
        val upAccepted = try {
            assertEquals("Normal DocumentsUI release keeps the same finger tool", MotionEvent.TOOL_TYPE_FINGER, up.getToolType(0))
            automation.injectInputEvent(up, true)
        } finally { up.recycle() }
        assertTrue("Exact stable DocumentsUI target receives normal touchscreen down/up", downAccepted && upAccepted)
        return true
    }

    private fun hasInteractivePreviewAt(root: AccessibilityNodeInfo, packageName: String, x: Int, y: Int): Boolean {
        val text = root.text?.toString().orEmpty()
        val description = root.contentDescription?.toString().orEmpty()
        val preview = (text + " " + description).contains("preview", ignoreCase = true)
        val bounds = Rect().also(root::getBoundsInScreen)
        if (root.packageName?.toString() == packageName && root.isVisibleToUser && root.isEnabled && preview &&
            bounds.contains(x, y) && (root.isClickable || root.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })) return true
        for (index in 0 until root.childCount) {
            val child = root.getChild(index) ?: continue
            try { if (hasInteractivePreviewAt(child, packageName, x, y)) return true }
            finally { child.recycle() }
        }
        return false
    }

    private fun awaitDocumentsIdle(deadline: Long): Boolean {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        while (SystemClock.uptimeMillis() < deadline) {
            val remaining = deadline - SystemClock.uptimeMillis()
            try {
                automation.waitForIdle(minOf(150L, remaining).coerceAtLeast(1L), minOf(1_000L, remaining).coerceAtLeast(1L))
                return true
            } catch (_: java.util.concurrent.TimeoutException) {
                // Keep retrying within the original chooser deadline only.
            }
        }
        return false
    }

    private fun awaitImportedPaneRendered(
        activity: PaneActivity,
        owner: PhysicalFixturePaths.Owner,
        scope: Scope,
        paneId: String,
    ) {
        val deadline = SystemClock.uptimeMillis() + 30_000L
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val state = PhysicalFixturePaths.existingViewModel(activity, PaneViewModel::class.java).state.value
                val read = state.paneReadContext
                val view = activity.findViewById<TextView>(R.id.terminal_text)
                if (read != null) PhysicalFixturePaths.assertActivityOwner(activity, owner,
                    NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = paneId), read)
                ready = activity.intent.getStringExtra(PaneActivity.EXTRA_PANE_ID) == paneId &&
                    state.pane?.paneId == paneId && read?.key?.host == scope.host && read?.key?.session == scope.session &&
                    read?.key?.subjectIdentity == paneId &&
                    state.savedCopy == null && state.lastSuccessAt != null && read != null &&
                    PhysicalFixturePaths.isCurrentActivityActor(activity, read) &&
                    view?.isShown == true && !view.text.isNullOrEmpty()
            }
            if (ready) return
            SystemClock.sleep(100)
        }
        error("Native pane did not render the exact live pane under its current read actor")
    }

    private fun awaitHistoryRendered(activity: HistoryActivity) {
        val deadline = SystemClock.uptimeMillis() + 30_000L
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val entries = activity.findViewById<android.view.ViewGroup>(R.id.history_entries)
                val state = activity.findViewById<TextView>(R.id.history_state)
                ready = activity.findViewById<TextView>(R.id.history_subtitle)?.text?.isNotBlank() == true &&
                    entries?.isShown == true && entries.childCount > 0 &&
                    state?.text?.toString() != activity.getString(R.string.history_loading)
            }
            if (ready) return
            SystemClock.sleep(100)
        }
        error("Native History screen did not render actual journal entries")
    }

    private fun awaitPreviewReady(activity: LinkImportActivity) {
        val deadline = SystemClock.uptimeMillis() + 20_000L
        while (SystemClock.uptimeMillis() < deadline) {
            var enabled = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                enabled = activity.findViewById<View>(R.id.link_import_continue)?.isEnabled == true
            }
            if (enabled) return
            SystemClock.sleep(100)
        }
        error("The native link preview did not admit an explicit Continue action")
    }

    private inline fun <reified T : Activity> awaitResumed(label: String): T {
        val deadline = SystemClock.uptimeMillis() + 25_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val current = resumedActivity()
            if (current is T) return current
            SystemClock.sleep(100)
        }
        error("Timed out waiting for $label")
    }

    private fun resumedActivity(): Activity? {
        fun resolve(): Activity? = ActivityLifecycleMonitorRegistry.getInstance()
            .getActivitiesInStage(Stage.RESUMED).lastOrNull()
        if (Looper.myLooper() == Looper.getMainLooper()) return resolve()
        var result: Activity? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            result = resolve()
        }
        return result
    }

    private fun navigationUrl(
        origin: com.lateapex.collie.domain.CollieOrigin,
        pane: String,
        scope: Scope,
        history: Boolean,
    ): String = buildString {
        append(origin.value.trimEnd('/'))
        append("/pane/")
        append(Uri.encode(pane))
        if (history) append("/history")
        val query = mutableListOf<String>()
        scope.host?.let { query += "h=${Uri.encode(it)}" }
        scope.session?.let { query += "s=${Uri.encode(it)}" }
        if (query.isNotEmpty()) append("?").append(query.joinToString("&"))
    }

    private fun required(args: android.os.Bundle, name: String): String =
        requireNotNull(args.getString(name)?.takeIf(String::isNotBlank)) { "Explicit $name is required for this physical phase" }

    private fun boundedId(value: String) {
        assertTrue("Supplied pane ID must be a bounded native identifier", value.matches(Regex("[A-Za-z0-9:._-]{1,128}")))
    }

    private fun boundedQrName(value: String): String {
        assertTrue("Only a task-owned QR image can be opened from DocumentsUI",
            value.matches(Regex("cc13-[A-Za-z0-9_-]{1,48}\\.(png|jpg|jpeg)")))
        return value
    }

    private companion object {
        const val REQUIRED_ORIGIN = "https://prod.lateapexllc.com/completion/"
        val ALL_PHASES = setOf("paste", "share", "qr", "pairing")
        val NAVIGATION_PHASES = setOf("paste", "share", "qr")
        val DOCUMENT_PACKAGES = setOf("com.google.android.documentsui", "com.android.documentsui")
    }
}
