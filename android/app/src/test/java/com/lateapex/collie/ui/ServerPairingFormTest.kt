package com.lateapex.collie.ui

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.ControlledStartupApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.PairingAttemptMarker
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.ServerConnectionWitness
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = ControlledStartupApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ServerPairingFormTest {
    private val context: Context = ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.Theme_Collie)
    private val opener = PairingFormOpenerTicket("opened-by-management-7")

    @Test fun submitSendsNormalizedFrozenCandidateWithDistinctNamesAndRedactsCode() {
        val callbacks = Recorder()
        val form = form(callbacks)
        form.input("server-name").setText("GPU workstation")
        form.input("server-origin").setText(" HTTPS://Example.COM:443/collie/ ")
        form.input("device-label").setText("  Chris's phone  ")
        form.input("pairing-code").setText("  code  ")

        form.button("submit").performClick()

        val (submitStamp, submitted) = callbacks.submitted.single()
        assertEquals("https://example.com/collie/", submitted.normalizedOrigin.value)
        assertEquals("GPU workstation", submitted.friendlyName)
        assertEquals("Chris's phone", submitted.deviceLabel)
        assertEquals("code", submitted.pairingCode)
        assertTrue(submitted.toString().contains("fields=<redacted>"))
        assertFalse(submitted.toString().contains("code"))
        assertFalse(submitted.toString().contains("example.com"))
        assertFalse(submitted.toString().contains("GPU workstation"))
        assertFalse(form.render(submitStamp.copy(openerTicket = PairingFormOpenerTicket("different-opener")), 1, PairingFormState.Pairing))
        assertTrue(form.render(submitStamp, 1, PairingFormState.Pairing))
        assertTrue(form.render(submitStamp, 2, PairingFormState.SavingOnThisPhone))
        assertFalse(form.render(submitStamp, 1, PairingFormState.Checking))
    }

    @Test fun allEditableFieldsUseTheRequiredServiceSuppliedBounds() {
        val callbacks = Recorder()
        val form = form(callbacks)
        form.input("server-name").setText("n".repeat(90))
        form.input("server-origin").setText("https://host.example/" + "x".repeat(3000))
        form.input("device-label").setText("d".repeat(90))
        form.input("pairing-code").setText("c".repeat(90))

        assertEquals(80, form.input("server-name").text.length)
        assertEquals(2048, form.input("server-origin").text.length)
        assertEquals(48, form.input("device-label").text.length)
        assertEquals(64, form.input("pairing-code").text.length)
    }

    @Test fun hostAppliesSecureResizeBeforePresentationAndRestoresWindowPolicyOnStop() {
        val activityController = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = activityController.get()
        val originalMode = activity.window.attributes.softInputMode
        val form = form(Recorder())
        val host = ServerPairingFormHost(activity, activity.lifecycle, form)

        host.attach()

        assertNotEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        assertEquals(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            activity.window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
        assertTrue(form.isEnabled)

        activityController.pause().stop()

        assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        assertEquals(originalMode, activity.window.attributes.softInputMode)
        assertFalse(form.isEnabled)
        host.close()
        host.close()
        assertEquals(originalMode, activity.window.attributes.softInputMode)
        assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
    }

    @Test fun pairingActivityIntentsCarryOnlyModeNavigationRevisionAndOptionalOpaqueServerId() {
        val add = ServerPairingActivity.addIntent(context, 17)
        assertEquals(ServerPairingActivity::class.java.name, add.component?.className)
        assertEquals(setOf(ServerPairingActivity.EXTRA_MODE, ServerPairingActivity.EXTRA_NAVIGATION_REVISION), add.extras?.keySet())
        assertEquals("add", add.getStringExtra(ServerPairingActivity.EXTRA_MODE))
        assertEquals(17L, add.getLongExtra(ServerPairingActivity.EXTRA_NAVIGATION_REVISION, -1))

        val id = ServerId.random()
        val incarnation = java.util.UUID.randomUUID().toString()
        val repair = ServerPairingActivity.repairIntent(context, id, 19, 6, incarnation)
        assertEquals(setOf(ServerPairingActivity.EXTRA_MODE, ServerPairingActivity.EXTRA_SERVER_ID,
            ServerPairingActivity.EXTRA_NAVIGATION_REVISION, ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_REVISION,
            ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION), repair.extras?.keySet())
        assertEquals("repair", repair.getStringExtra(ServerPairingActivity.EXTRA_MODE))
        assertEquals(id.value, repair.getStringExtra(ServerPairingActivity.EXTRA_SERVER_ID))
        assertEquals(19L, repair.getLongExtra(ServerPairingActivity.EXTRA_NAVIGATION_REVISION, -1))
        assertEquals(6L, repair.getLongExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_REVISION, -1))
        assertEquals(incarnation, repair.getStringExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION))
        val missingLegacyTuple = android.content.Intent(repair).also {
            it.removeExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION)
        }
        assertUnavailableRoute(missingLegacyTuple)
        val explicitMissingIncarnation = ServerPairingActivity.repairIntent(context, id, 19, 6, null)
        assertTrue(explicitMissingIncarnation.extras?.keySet()?.contains(
            ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION) == true)
        assertNull(explicitMissingIncarnation.getStringExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION))
        assertFalse(repair.extras.toString().contains("code"))
        assertFalse(repair.extras.toString().contains("token"))
        assertFalse(repair.extras.toString().contains("origin"))
        assertThrows(IllegalArgumentException::class.java) { ServerPairingActivity.addIntent(context, 0) }
    }

    private fun assertUnavailableRoute(intent: android.content.Intent) {
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        app.bootstrap { }
        val activity = Robolectric.buildActivity(ServerPairingActivity::class.java, intent).create().get()
        val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as android.view.ViewGroup
        assertEquals(activity.getString(R.string.server_pairing_failure_unavailable),
            (root.getChildAt(0) as TextView).text.toString())
        val cancel = descendants(root).filterIsInstance<MaterialButton>().single {
            it.text.toString() == activity.getString(R.string.server_pairing_cancel)
        }
        assertTrue(cancel.performClick())
        assertTrue(activity.isFinishing)
    }

    private fun assertScrollableAboveKeyboard(view: android.view.ViewGroup) {
        val scroll = view.getChildAt(0)
        assertTrue(scroll is android.widget.ScrollView)
        ViewCompat.dispatchApplyWindowInsets(
            view,
            WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 42, 0, 24))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 260))
                .build(),
        )
        assertEquals(42, view.paddingTop)
        assertEquals(260, view.paddingBottom)
        val exact = View.MeasureSpec.EXACTLY
        view.measure(View.MeasureSpec.makeMeasureSpec(360, exact), View.MeasureSpec.makeMeasureSpec(420, exact))
        view.layout(0, 0, 360, 420)
        assertTrue("The last controls remain reachable with the keyboard open", scroll.canScrollVertically(1))
    }

    @Test fun productionActivityOpensOnlyAfterReadyAndUsesSecureFreshForm() {
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        app.bootstrap { }
        assertTrue(app.container.savedServerManagementEnabled)
        val revision = app.container.dashboardNavigation.capture().revision
        val activityController = Robolectric.buildActivity(
            ServerPairingActivity::class.java,
            ServerPairingActivity.addIntent(app, revision),
        ).setup()
        val activity = activityController.get()
        fun assertPairingPrivacyContract(): EditText {
            val content = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
            val viewport = content.getChildAt(0) as android.widget.FrameLayout
            val form = viewport.getChildAt(0) as ServerPairingForm
            assertScrollableAboveKeyboard(viewport)
            val formContent = form.getChildAt(0)
            assertEquals(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
                form.importantForAutofill)
            assertEquals(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
                formContent.importantForAutofill)
            assertFalse(form.isSaveEnabled)

            val fields = listOf("server-name", "server-origin", "device-label", "pairing-code")
                .map { tag -> requireNotNull(form.findViewWithTag<EditText>(tag)) }
            fields.forEach { field ->
                assertEquals(android.view.View.IMPORTANT_FOR_AUTOFILL_NO, field.importantForAutofill)
                assertFalse(field.isSaveEnabled)
            }
            val pairingCode = fields.last()
            val expectedInputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            assertEquals(expectedInputType, pairingCode.inputType)
            assertEquals(0, pairingCode.inputType and android.text.InputType.TYPE_MASK_VARIATION)
            assertEquals(0, pairingCode.inputType and android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
            assertEquals(0, pairingCode.inputType and android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
            assertEquals(0, pairingCode.inputType and android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
            assertNotEquals(0, pairingCode.inputType and android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
            assertNotEquals(0, pairingCode.inputType and android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
            assertNotEquals(0, pairingCode.imeOptions and
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
            assertNotEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            return pairingCode
        }

        val code = assertPairingPrivacyContract()
        code.setText("transient pairing secret")

        activityController.pause().stop()

        assertEquals("", code.text.toString())
        assertNull(code.tag)
        assertFalse(code.isEnabled)
        assertFalse(code.isSaveEnabled)
        assertNotEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        activityController.start().resume()
        val reopenedCode = assertPairingPrivacyContract()
        assertNotSame(code, reopenedCode)
        assertEquals("", reopenedCode.text.toString())
        activityController.destroy()
    }

    @Test fun malformedActivityRouteFailsClosedWithoutCapturingCurrentNavigation() {
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        app.bootstrap { }
        val intent = android.content.Intent(app, ServerPairingActivity::class.java)
            .putExtra(ServerPairingActivity.EXTRA_MODE, "add")
        val activity = Robolectric.buildActivity(ServerPairingActivity::class.java, intent).create().get()
        val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as android.view.ViewGroup
        val message = root.getChildAt(0) as TextView
        assertEquals(activity.getString(R.string.server_pairing_failure_unavailable), message.text.toString())
    }

    @Test fun activityResultParserAcceptsOnlyExactSavedRowAndOriginalCasReceipt() {
        val id = ServerId.random()
        val incarnation = java.util.UUID.randomUUID().toString()
        val base = android.content.Intent()
            .putExtra(ServerPairingActivity.EXTRA_RESULT_KIND, ServerPairingActivity.RESULT_SAVED_SERVER)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_SERVER_ID, id.value)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_CREDENTIAL_INCARNATION, incarnation)
        val localOnly = requireNotNull(ServerPairingActivity.parseResult(base))
        assertEquals(id, localOnly.serverId)
        assertEquals(incarnation, localOnly.credentialIncarnation)
        assertNull(localOnly.navigationReceipt)

        val receiptIntent = android.content.Intent(base)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_ATTEMPT_ID, java.util.UUID.randomUUID().toString())
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_EXPECTED_REVISION, 12L)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_COMMITTED_REVISION, 13L)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_SELECTION_KIND, "one")
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_SELECTION_SERVER_ID, id.value)
        val parsed = requireNotNull(ServerPairingActivity.parseResult(receiptIntent))
        assertEquals(id, parsed.navigationReceipt?.selection.let { (it as? com.lateapex.collie.domain.DashboardSelection.OneServer)?.serverId })
        assertEquals(12L, parsed.navigationReceipt?.expectedNavigationRevision)
        assertEquals(13L, parsed.navigationReceipt?.committedNavigationRevision)

        val noOpAllReceipt = android.content.Intent(base)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_ATTEMPT_ID, java.util.UUID.randomUUID().toString())
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_EXPECTED_REVISION, 20L)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_COMMITTED_REVISION, 20L)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_SELECTION_KIND, "all")
        assertEquals(com.lateapex.collie.domain.DashboardSelection.AllServers,
            ServerPairingActivity.parseResult(noOpAllReceipt)?.navigationReceipt?.selection)

        val mismatchedSelection = android.content.Intent(receiptIntent)
            .putExtra(ServerPairingActivity.EXTRA_RESULT_NAVIGATION_SELECTION_SERVER_ID, ServerId.random().value)
        assertNull(ServerPairingActivity.parseResult(mismatchedSelection))
        assertNull(ServerPairingActivity.parseResult(android.content.Intent(base).putExtra("credential", "secret")))
    }

    @Test fun productionActivityNeverOpensPairingWhenStartupReadinessIsIncomplete() {
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        app.omittedStep = "presentation"
        app.bootstrap { }
        assertFalse(app.container.savedServerManagementEnabled)
        val activity = Robolectric.buildActivity(
            ServerPairingActivity::class.java,
            // A valid inert opener proves the strict readiness branch itself, not factory validation.
            ServerPairingActivity.addIntent(app, 1L),
        ).create().get()
        val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as android.view.ViewGroup
        val message = root.getChildAt(0) as TextView
        assertEquals(activity.getString(R.string.server_pairing_failure_unavailable), message.text.toString())
    }

    @Test fun queuedRepairForAStopsAtActivityOpenWhenSameIdNowNamesCredentialB() = MultiEndpointHttpsFixture().use { https ->
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        app.httpClientOverride = https.client
        app.bootstrap { }
        val id = ServerId.random()
        val origin = OriginValidator().requireValid(https.endpoints[0].baseUrl)
        val saved = SavedServer(id, "Server A", Connection(origin, "phone", "token-a"))
        val tapRecord = (app.container.serverRegistry.insert(saved, credentialIncarnationId = null) as RegistryMutationResult.Committed)
            .capture.find(id)!!
        assertNull(tapRecord.credentialIncarnationId)
        val navigationRevision = app.container.dashboardNavigation.capture().revision
        assertTrue(navigationRevision >= 1)
        val route = ServerPairingActivity.repairIntent(app, tapRecord.serverId, navigationRevision,
            tapRecord.credentialRevision, tapRecord.credentialIncarnationId)
        val successor = Connection(tapRecord.normalizedBaseUrl, "phone", "token-b")
        assertTrue(app.container.serverRegistry.replaceCredential(
            ServerConnectionWitness(tapRecord.serverId, tapRecord.credentialRevision,
                tapRecord.credentialIncarnationId, tapRecord.connection), successor) is RegistryMutationResult.Committed)

        val activityController = Robolectric.buildActivity(ServerPairingActivity::class.java, route).setup()
        val activity = activityController.get()
        val content = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
        val root = content.getChildAt(0) as android.view.ViewGroup
        assertEquals(activity.getString(R.string.server_pairing_failure_unavailable),
            (root.getChildAt(0) as TextView).text.toString())
        assertNull(content.findViewWithTag<EditText>("pairing-code"))
        assertEquals(0, https.endpoints[0].server.requestCount)
        assertEquals(0, https.endpoints[1].server.requestCount)
        activityController.destroy()
        Unit
    }

    @Test fun uncertaintyReviewAcknowledgmentIsExactRootEpochAndMarkerFenced() {
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        app.bootstrap { }
        val id = ServerId.random()
        val origin = OriginValidator().requireValid("https://uncertain-review.fixture/mount/")
        val saved = SavedServer(id, "Review server", Connection(origin, "phone", "token-a"))
        val row = (app.container.serverRegistry.insert(saved) as RegistryMutationResult.Committed).capture.find(id)!!
        val navRevision = app.container.dashboardNavigation.capture().revision
        assertTrue(navRevision >= 1)
        val currentMarker = PairingAttemptMarker(
            attemptId = java.util.UUID.randomUUID().toString(), serverId = row.serverId,
            mode = PairingAttemptMarker.Mode.REPAIR, startedAtMillis = 1L,
            origin = row.normalizedBaseUrl.value, originalNavigationRevision = navRevision,
            phase = PairingAttemptMarker.Phase.DISPATCHED,
            originalCredentialRevision = row.credentialRevision,
            originalCredentialIncarnation = row.credentialIncarnationId,
        )
        app.container.pairingAttemptMarkerStore.begin(currentMarker)
        val activityController = Robolectric.buildActivity(ServerPairingActivity::class.java,
            ServerPairingActivity.repairIntent(app, row.serverId, navRevision, row.credentialRevision,
                row.credentialIncarnationId)).setup()
        val activity = activityController.get()
        val content = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
        val firstRoot = content.getChildAt(0) as android.view.ViewGroup
        assertScrollableAboveKeyboard(firstRoot)
        val firstAck = reviewButton(firstRoot)
        assertNotNull(firstAck)
        assertTrue(descendants(firstRoot).filterIsInstance<TextView>()
            .any { it.text.toString().contains(row.normalizedBaseUrl.value) })

        app.container.pairingAttemptMarkerStore.beforeCommitForTesting = { error("controlled review write failure") }
        requireNotNull(firstAck).performClick()
        app.container.pairingAttemptMarkerStore.beforeCommitForTesting = {}
        assertEquals(listOf(currentMarker), app.container.serverPairingService.uncertainAttempts())
        val replacementRoot = content.getChildAt(0) as android.view.ViewGroup
        val replacementAck = reviewButton(replacementRoot)
        assertNotNull(replacementAck)
        assertNotSame(firstAck, replacementAck)
        requireNotNull(firstAck).performClick()
        assertEquals(listOf(currentMarker), app.container.serverPairingService.uncertainAttempts())
        assertNull(content.findViewWithTag<EditText>("pairing-code"))

        val originLabel = descendants(replacementRoot).filterIsInstance<TextView>()
            .first { it.text.toString().contains(row.normalizedBaseUrl.value) }
        activityController.pause().stop()
        requireNotNull(replacementAck).performClick()
        assertEquals("", originLabel.text.toString())
        assertEquals(listOf(currentMarker), app.container.serverPairingService.uncertainAttempts())
        assertNull(content.findViewWithTag<EditText>("pairing-code"))
        activityController.start().resume()
        val reopenedRoot = content.getChildAt(0) as android.view.ViewGroup
        assertNotSame(replacementRoot, reopenedRoot)
        assertNotNull(reviewButton(reopenedRoot))
        requireNotNull(replacementAck).performClick()
        assertEquals(listOf(currentMarker), app.container.serverPairingService.uncertainAttempts())
        val cancel = descendants(reopenedRoot).filterIsInstance<MaterialButton>().single {
            it.text.toString() == activity.getString(R.string.server_pairing_cancel)
        }
        assertTrue(cancel.performClick())
        assertTrue(activity.isFinishing)
        assertEquals(listOf(currentMarker), app.container.serverPairingService.uncertainAttempts())
        activityController.destroy()
    }

    @Test fun stoppedRepairReopensOnlyIfTheOriginalCredentialTupleStillMatches() = MultiEndpointHttpsFixture().use { https ->
        val app = ApplicationProvider.getApplicationContext<ControlledStartupApplication>()
        app.httpClientOverride = https.client
        app.bootstrap { }
        val id = ServerId.random()
        val origin = OriginValidator().requireValid(https.endpoints[0].baseUrl)
        val saved = SavedServer(id, "Server A", Connection(origin, "phone", "token-a"))
        val row = (app.container.serverRegistry.insert(saved) as RegistryMutationResult.Committed).capture.find(id)!!
        val navRevision = app.container.dashboardNavigation.capture().revision
        assertTrue(navRevision >= 1)
        val activityController = Robolectric.buildActivity(ServerPairingActivity::class.java,
            ServerPairingActivity.repairIntent(app, row.serverId, navRevision, row.credentialRevision,
                row.credentialIncarnationId)).setup()
        val activity = activityController.get()
        val oldCode = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
            .findViewWithTag<EditText>("pairing-code")
        assertNotNull(oldCode)
        oldCode.setText("must be scrubbed")
        activityController.pause().stop()
        assertEquals("", oldCode.text.toString())

        val successor = Connection(row.normalizedBaseUrl, "phone", "token-b")
        assertTrue(app.container.serverRegistry.replaceCredential(ServerConnectionWitness(
            row.serverId, row.credentialRevision, row.credentialIncarnationId, row.connection), successor)
            is RegistryMutationResult.Committed)
        activityController.start().resume()

        val content = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
        val root = content.getChildAt(0) as android.view.ViewGroup
        assertEquals(activity.getString(R.string.server_pairing_failure_unavailable),
            (root.getChildAt(0) as TextView).text.toString())
        assertNull(content.findViewWithTag<EditText>("pairing-code"))
        assertEquals(0, app.container.serverPairingService.uncertainAttempts().size)
        assertEquals(0, https.endpoints[0].server.requestCount)
        assertEquals(0, https.endpoints[1].server.requestCount)
        activityController.destroy()
        Unit
    }

    private fun reviewButton(root: android.view.ViewGroup): MaterialButton? =
        descendants(root).filterIsInstance<MaterialButton>().firstOrNull {
            it.text.toString() == context.getString(R.string.server_pairing_review_acknowledge)
        }

    private fun descendants(root: android.view.ViewGroup): List<android.view.View> = buildList {
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            add(child)
            if (child is android.view.ViewGroup) addAll(descendants(child))
        }
    }

    @Test fun editingCandidateCancelsOldTicketAndRejectsItsLateSuccess() {
        val callbacks = Recorder()
        val form = form(callbacks)
        fill(form, "first.example")
        form.button("submit").performClick()
        val (submitStamp, old) = callbacks.submitted.single()
        assertEquals(opener, submitStamp.openerTicket)
        assertEquals(old.ticket, submitStamp.attemptTicket)
        assertTrue(form.render(submitStamp, 1, PairingFormState.Pairing))

        form.input("server-origin").setText("https://second.example")

        assertEquals(listOf(submitStamp), callbacks.cancelled)
        assertFalse(form.render(submitStamp, 2, PairingFormState.Saved(ServerId.random(), "Old server")))
        form.input("device-label").setText("phone")
        form.input("pairing-code").setText("new-code")
        form.button("submit").performClick()
        val current = callbacks.submitted.last().second
        assertNotEquals(old.ticket, current.ticket)
        assertEquals("https://second.example/", current.normalizedOrigin.value)
    }

    @Test fun cancelScrubsCodeAndRejectsLateCallbackWithoutSubmittingAgain() {
        val callbacks = Recorder()
        val form = form(callbacks)
        fill(form, "first.example")
        form.button("submit").performClick()
        val (submitStamp, candidate) = callbacks.submitted.single()
        val ticket = candidate.ticket
        val retainedPrimary = form.button("submit")
        val retainedCode = form.input("pairing-code")
        form.button("cancel").performClick()

        assertEquals(listOf(submitStamp), callbacks.cancelled)
        assertEquals(listOf(submitStamp), callbacks.closed)
        assertFalse(form.render(submitStamp, 2, PairingFormState.Saved(ServerId.random(), "First")))
        assertTrue(retainedCode.text.isNullOrEmpty())
        assertNull(retainedCode.contentDescription)
        assertEquals(1, callbacks.submitted.size)
        retainedPrimary.isEnabled = true
        retainedPrimary.performClick()
        assertEquals(1, callbacks.submitted.size)
        assertTrue(callbacks.recoveries.isEmpty())
    }

    @Test fun hostStopSynchronouslyDisarmsPendingAttemptAndRequestsOnlyBestEffortCancellation() {
        val callbacks = Recorder()
        val form = form(callbacks)
        fill(form, "pending.example")
        form.button("submit").performClick()
        val (submitStamp, candidate) = callbacks.submitted.single()
        val oldSubmit = form.button("submit")
        val codeField = form.input("pairing-code")

        form.onHostStop()
        form.onHostStop()
        oldSubmit.isEnabled = true
        oldSubmit.performClick()

        assertEquals(listOf(submitStamp), callbacks.cancelled)
        assertEquals(1, callbacks.submitted.size)
        assertFalse(form.render(submitStamp, 1, PairingFormState.Saved(ServerId.random(), "Late")))
        assertTrue(codeField.text.isNullOrEmpty())
        assertTrue(callbacks.closed.isEmpty())
    }

    @Test fun throwingCancelCallbackCannotInterruptHostStopScrubOrIdempotence() {
        val callbacks = Recorder(throwOnCancel = true)
        val form = form(callbacks)
        fill(form, "pending.example")
        form.button("submit").performClick()
        val (submitStamp, _) = callbacks.submitted.single()
        val oldPrimary = form.button("submit")
        val oldCode = form.input("pairing-code")

        form.onHostStop()
        form.onHostStop()
        oldPrimary.isEnabled = true
        oldPrimary.performClick()

        assertEquals(1, callbacks.cancelCalls)
        assertEquals(listOf(submitStamp), callbacks.cancelled)
        assertTrue(oldCode.text.isNullOrEmpty())
        assertNull(oldCode.contentDescription)
        assertEquals(1, callbacks.submitted.size)
        assertFalse(form.render(submitStamp, 2, PairingFormState.Saved(ServerId.random(), "Late")))
        assertTrue(callbacks.closed.isEmpty())
    }

    @Test fun throwingCancelCallbackCannotPreventExplicitCloseOrResubmit() {
        val callbacks = Recorder(throwOnCancel = true)
        val form = form(callbacks)
        fill(form, "pending.example")
        form.button("submit").performClick()
        val (submitStamp, _) = callbacks.submitted.single()
        val oldPrimary = form.button("submit")
        val oldCode = form.input("pairing-code")

        form.button("cancel").performClick()
        oldPrimary.isEnabled = true
        oldPrimary.performClick()

        assertEquals(1, callbacks.cancelCalls)
        assertEquals(listOf(submitStamp), callbacks.cancelled)
        assertEquals(listOf(submitStamp), callbacks.closed)
        assertTrue(oldCode.text.isNullOrEmpty())
        assertNull(oldCode.contentDescription)
        assertEquals(1, callbacks.submitted.size)
        assertFalse(form.render(submitStamp, 2, PairingFormState.Saved(ServerId.random(), "Late")))
    }

    @Test fun throwingCancelCallbackDuringEditLeavesOldTicketInvalidAndDoesNotReplay() {
        val callbacks = Recorder(throwOnCancel = true)
        val form = form(callbacks)
        fill(form, "first.example")
        form.button("submit").performClick()
        val (submitStamp, _) = callbacks.submitted.single()
        val oldPrimary = form.button("submit")
        val code = form.input("pairing-code")
        val label = form.input("device-label")

        form.input("server-origin").setText("https://second.example")
        oldPrimary.isEnabled = true
        oldPrimary.performClick()

        assertEquals(1, callbacks.cancelCalls)
        assertEquals(listOf(submitStamp), callbacks.cancelled)
        assertTrue(code.text.isNullOrEmpty())
        assertTrue(label.text.isNullOrEmpty())
        assertEquals(context.getString(R.string.server_pairing_code), code.contentDescription)
        assertEquals(1, callbacks.submitted.size)
        assertFalse(form.render(submitStamp, 2, PairingFormState.Saved(ServerId.random(), "Late")))
    }

    @Test fun nonRuntimeCancellationFailureCannotEscapeStopCloseOrInputEditing() {
        for (action in listOf("stop", "close", "edit")) {
            val callbacks = Recorder(throwOnCancel = true,
                cancellationFailure = java.io.IOException("controlled cancel enqueue failure"))
            val form = form(callbacks)
            fill(form, "original.example")
            val retainedInputs = listOf("server-name", "server-origin", "device-label", "pairing-code").map { form.input(it) }
            form.button("submit").performClick()
            val originalStamp = callbacks.submitted.single().first
            when (action) {
                "stop" -> { form.onHostStop(); form.onHostStop() }
                "close" -> form.button("cancel").performClick()
                "edit" -> form.input("server-origin").setText("https://replacement.example/")
            }
            assertEquals(1, callbacks.cancelCalls)
            assertEquals(listOf(originalStamp), callbacks.cancelled)
            assertEquals(1, callbacks.submitted.size)
            assertTrue(callbacks.opened.isEmpty()); assertTrue(callbacks.recoveries.isEmpty())
            assertFalse(form.render(originalStamp, 1, PairingFormState.Saved(ServerId.random(), "late server")))
            if (action == "edit") {
                assertTrue(form.input("pairing-code").text.isNullOrEmpty())
                assertTrue(form.input("device-label").text.isNullOrEmpty())
                assertTrue(callbacks.closed.isEmpty())
                form.dispose()
            } else {
                retainedInputs.forEach { input ->
                    assertTrue(input.text.isNullOrEmpty()); assertNull(input.contentDescription)
                }
                assertEquals(if (action == "close") 1 else 0, callbacks.closed.size)
            }
        }
    }

    @Test fun stoppedFormDisarmsOldDuplicateAndRecoveryButtonsAndCannotRestart() {
        val callbacks = Recorder()
        val form = form(callbacks)
        fill(form, "duplicate.example")
        form.button("submit").performClick()
        val ticket = callbacks.submitted.single().second.ticket
        val stamp = callbacks.submitted.single().first
        assertTrue(form.render(stamp, 1, PairingFormState.Duplicate(ServerId.random(), "Desktop")))
        val oldOpenButton = form.button("open-existing")

        form.onHostStop()
        form.onHostStart()
        oldOpenButton.isEnabled = true
        oldOpenButton.performClick()

        assertTrue(callbacks.opened.isEmpty())
        assertFalse(form.render(stamp, 2, PairingFormState.Saved(ServerId.random(), "Desktop")))
        assertNull(oldOpenButton.text.toString().takeIf { it.isNotEmpty() })
        assertNull(oldOpenButton.contentDescription)
        assertTrue(callbacks.cancelled.isEmpty())
        assertFalse(form.isEnabled)
    }

    @Test fun stoppedRecoveryButtonCannotInvokeItsPreviouslyOfferedAction() {
        val callbacks = Recorder()
        val form = form(callbacks)
        fill(form, "uncertain.example")
        form.button("submit").performClick()
        val ticket = callbacks.submitted.single().second.ticket
        val stamp = callbacks.submitted.single().first
        assertTrue(form.render(stamp, 1, PairingFormState.RemotePairedLocalSaveFailed(
            RecoveryOffer("recover-18", R.string.server_pairing_recovery_continue, R.string.server_pairing_recovery_explanation),
        )))
        val oldRecoveryButton = form.button("recovery")

        form.onHostStop()
        form.onHostStop()
        oldRecoveryButton.isEnabled = true
        oldRecoveryButton.performClick()

        assertTrue(callbacks.recoveries.isEmpty())
        assertTrue(callbacks.cancelled.isEmpty())
        assertNull(oldRecoveryButton.text.toString().takeIf { it.isNotEmpty() })
        assertNull(oldRecoveryButton.contentDescription)
    }

    @Test fun duplicateStateOpensOnlyTheServerIdReturnedByTheRegistryController() {
        val callbacks = Recorder()
        val form = form(callbacks)
        fill(form, "duplicate.example")
        form.button("submit").performClick()
        val ticket = callbacks.submitted.single().second.ticket
        val duplicateId = ServerId.random()

        val stamp = callbacks.submitted.single().first
        assertTrue(form.render(stamp, 1, PairingFormState.Duplicate(duplicateId, "Desktop")))
        form.button("open-existing").performClick()
        assertEquals(1, callbacks.opened.size)
        assertEquals(opener, callbacks.opened.single().first.openerTicket)
        assertEquals(ticket, callbacks.opened.single().first.attemptTicket)
        assertEquals(duplicateId, callbacks.opened.single().second)
        assertFalse(form.render(stamp, 2, PairingFormState.Saved(ServerId.random(), "Wrong")))
    }

    @Test fun remoteSuccessLocalFailureRequiresExplicitControllerRecoveryAction() {
        val callbacks = Recorder()
        val form = form(callbacks)
        fill(form, "uncertain.example")
        form.button("submit").performClick()
        val (stamp, candidate) = callbacks.submitted.single()
        val ticket = candidate.ticket
        val state = PairingFormState.RemotePairedLocalSaveFailed(
            RecoveryOffer("recover-17", R.string.server_pairing_recovery_continue, R.string.server_pairing_recovery_explanation),
        )

        assertTrue(form.render(stamp, 1, state))
        assertTrue(form.findViewWithTag<TextView>("status")!!.text.contains("may now list this phone"))
        form.button("recovery").performClick()
        form.button("recovery").isEnabled = true
        form.button("recovery").performClick()
        assertEquals(1, callbacks.recoveries.size)
        assertEquals(opener, callbacks.recoveries.single().first.openerTicket)
        assertEquals(ticket, callbacks.recoveries.single().first.attemptTicket)
        assertEquals("recover-17", callbacks.recoveries.single().second)
        assertEquals(1, callbacks.submitted.size)
    }

    @Test fun repairCandidateUsesExactSavedServerIdAndCannotEditItsDisplayNameOrOrigin() {
        val callbacks = Recorder()
        val id = ServerId.random()
        val form = ServerPairingForm(
            context,
            opener,
            PairingFormMode.Repair(id),
            callbacks,
            OriginValidator(),
            limits,
            RepairDisplay("Desktop", OriginValidator().requireValid("https://host.example/collie")),
        )
        form.onHostStart()
        form.input("device-label").setText("phone")
        form.input("pairing-code").setText("repair-code")
        form.button("submit").performClick()

        val candidate = callbacks.submitted.single().second
        assertEquals(PairingFormMode.Repair(id), candidate.mode)
        assertEquals("https://host.example/collie/", candidate.normalizedOrigin.value)
        assertNull(candidate.friendlyName)
        assertNull(form.findViewWithTag<EditText>("server-name"))
        assertNull(form.findViewWithTag<EditText>("server-origin"))
        val hiddenOrigin = form.privateEditText("origin")
        form.onHostStop()
        assertTrue(hiddenOrigin.text.isNullOrEmpty())
        assertNull(hiddenOrigin.contentDescription)
    }

    private val limits = PairingFormLimits(2048, 80, 48, 64)
    private fun form(callbacks: Recorder) = ServerPairingForm(
        context, opener, PairingFormMode.Add, callbacks, OriginValidator(), limits,
    ).also { it.onHostStart() }

    private fun fill(form: ServerPairingForm, host: String) {
        form.input("server-name").setText("Test server")
        form.input("server-origin").setText("https://$host")
        form.input("device-label").setText("phone")
        form.input("pairing-code").setText("pair-code")
    }

    private fun ServerPairingForm.input(tag: String) = requireNotNull(findViewWithTag<EditText>(tag))
    private fun ServerPairingForm.privateEditText(field: String): EditText =
        javaClass.getDeclaredField(field).apply { isAccessible = true }.get(this) as EditText
    private fun ServerPairingForm.button(tag: String) = requireNotNull(findViewWithTag<MaterialButton>(tag))

    private class Recorder(
        private val throwOnCancel: Boolean = false,
        private val cancellationFailure: Exception = IllegalStateException("cancel enqueue failed"),
    ) : ServerPairingFormCallbacks {
        val submitted = mutableListOf<Pair<PairingFormActionStamp, PairingCandidate>>()
        val cancelled = mutableListOf<PairingFormActionStamp>()
        var cancelCalls = 0
        val opened = mutableListOf<Pair<PairingFormActionStamp, ServerId>>()
        val recoveries = mutableListOf<Pair<PairingFormActionStamp, String>>()
        val closed = mutableListOf<PairingFormActionStamp>()
        override fun submit(stamp: PairingFormActionStamp, candidate: PairingCandidate) { submitted += stamp to candidate }
        override fun cancel(stamp: PairingFormActionStamp) {
            cancelCalls++
            cancelled += stamp
            if (throwOnCancel) throw cancellationFailure
        }
        override fun openExisting(stamp: PairingFormActionStamp, serverId: ServerId) { opened += stamp to serverId }
        override fun requestRecovery(stamp: PairingFormActionStamp, actionId: String) { recoveries += stamp to actionId }
        override fun close(stamp: PairingFormActionStamp) { closed += stamp }
    }
}
