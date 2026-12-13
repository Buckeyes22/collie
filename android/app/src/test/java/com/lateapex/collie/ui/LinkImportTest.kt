package com.lateapex.collie.ui

import android.content.Intent
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.SavedServerRemovalResult
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.withContext

@RunWith(RobolectricTestRunner::class)
class LinkImportTest {
    private val app = ApplicationProvider.getApplicationContext<CollieApplication>()
    private val origin = CollieOrigin("https://collie.example/completion/")
    private val pairUrl = "https://collie.example/completion/settings?pair=ABCD-EF23"
    private val fixtureOwners = mutableListOf<SavedFixtureOwner>()

    @Before fun clearConnection() {
        LegacyFixtureDependencies.arm(app.container)
        fixtureOwners.clear()
    }

    @org.junit.After fun removeFixtureOwners() {
        fixtureOwners.asReversed().forEach { runCatching { it.remove() } }
        fixtureOwners.clear()
        LegacyFixtureDependencies.close(app.container)
    }

    @Test fun cancellingAnAdmittedPreviewCannotHandOffOrPair() {
        val before = app.container.serverRegistry.capture()
        val candidate = requireNotNull(LinkImportCoordinator.parseExternal(pairUrl))
        val id = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, ownerFor(candidate)))
        val controller = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(app).putExtra(LinkImportHandoff.EXTRA_ID, id)).create().start().resume()
        val activity = controller.get()
        try {
            val proceed = activity.findViewById<android.view.View>(R.id.link_import_continue)
            assertTrue(proceed.isEnabled)
            assertTrue(activity.findViewById<android.view.View>(android.R.id.button2).performClick())
            assertTrue(activity.isFinishing)
            proceed.performClick()
            assertNull(shadowOf(activity).nextStartedActivity)
            assertEquals(before, app.container.serverRegistry.capture())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun pairedPaneAndHistoryRequireExactOriginMountAndBoundedTargets() {
        val connection = Connection(origin, "fixture", "fixture-token")
        val valid = LinkImportCoordinator.parse("https://collie.example/completion/pane/w1%3Ap2/history?h=peer&s=work", connection)
        assertTrue(valid is LinkImportCoordinator.Candidate.Navigation)
        assertEquals(CollieDeepLink.Pane("w1:p2", com.lateapex.collie.domain.Scope("peer", "work"), true),
            (valid as LinkImportCoordinator.Candidate.Navigation).target)
        for (raw in listOf(
            "http://collie.example/completion/pane/w1:p2", "https://other.example/completion/pane/w1:p2",
            "https://collie.example/pane/w1:p2", "https://user:password@collie.example/completion/pane/w1:p2",
            "https://collie.example/completion/pane/w1:p2?h=one&h=two", "https://collie.example/completion/pane/w1:p2?token=secret",
            "https://collie.example/completion/../pane/w1:p2", "https://collie.example/completion/pane/%2e%2e",
            "https://collie.example/completion/pane/w1%2fp2", "https://collie.example/completion/pane/w1:p2#private",
        )) assertNull(LinkImportCoordinator.parse(raw, connection))
        assertNull(LinkImportCoordinator.parse("https://collie.example/completion/pane/w1:p2", null))
        assertNull(LinkImportCoordinator.parse("https://collie.example/completion/pane/w1:p2", Connection(origin, "fixture", null)))
    }

    @Test fun pairingPreviewInfersOnlyOfficialSettingsMountAndCannotReplaceConfiguredOwner() {
        val candidate = LinkImportCoordinator.parse(pairUrl, null) as LinkImportCoordinator.Candidate.Pairing
        assertEquals(origin, candidate.origin)
        assertEquals("ABCD-EF23", candidate.code)
        assertFalse(candidate.toString().contains(candidate.code))
        assertNull(LinkImportCoordinator.parse(pairUrl, Connection(CollieOrigin("https://other.example/"), "other", null)))
        assertTrue(LinkImportCoordinator.parse(pairUrl + "#paired-devices", null) is LinkImportCoordinator.Candidate.Pairing)
        for (raw in listOf(pairUrl + "&pair=ABCD-EF23", pairUrl + "&h=peer", pairUrl + "#private",
            pairUrl.replace("ABCD-EF23", "short"), pairUrl.replace("/settings", "/pane/w1:p1"), "com.lateapex.collie:/oauth2redirect?code=private")) {
            assertNull(LinkImportCoordinator.parse(raw, null))
        }
    }

    @Test fun shareDispatcherRoutesOnlyOpaquePreviewAndConsumesPrivateExternalFields() {
        val input = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, pairUrl)
        val controller = Robolectric.buildActivity(OpenLinkActivity::class.java, input).create()
        val activity = controller.get()
        val next = shadowOf(activity).nextStartedActivity
        assertEquals(LinkImportActivity::class.java.name, next.component!!.className)
        assertNull(next.data)
        assertEquals(setOf(LinkImportHandoff.EXTRA_ID), next.extras!!.keySet())
        assertFalse(next.getStringExtra(LinkImportHandoff.EXTRA_ID)!!.contains("ABCD"))
        assertNull(activity.intent.data); assertNull(activity.intent.clipData)
        assertFalse(activity.intent.hasExtra(Intent.EXTRA_TEXT))
        // A preview capability cannot bypass the user's Continue button.
        assertNull(LinkImportHandoff.consumeConfirmed(next, app))
        controller.destroy()
    }

    @Test fun actualPreviewDoesNotPairAndContinuesOnlyThroughOneShotOpaqueGrant() {
        val before = app.container.serverRegistry.capture()
        val candidate = requireNotNull(LinkImportCoordinator.parseExternal(pairUrl))
        val owner = ownerFor(candidate)
        val id = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, owner))
        val controller = Robolectric.buildActivity(LinkImportActivity::class.java, LinkImportActivity.intent(app).putExtra(LinkImportHandoff.EXTRA_ID, id))
            .create().start().resume()
        val activity = controller.get()
        assertEquals(before, app.container.serverRegistry.capture())
        assertNull(shadowOf(activity).nextStartedActivity)
        assertFalse(activity.findViewById<TextView>(R.id.link_import_status).text.contains("ABCD-EF23"))
        assertEquals("", activity.findViewById<EditText>(R.id.link_import_input).text.toString())
        assertTrue(activity.findViewById<android.view.View>(R.id.link_import_continue).performClick())
        val next = shadowOf(activity).nextStartedActivity
        assertEquals(DashboardActivity::class.java.name, next.component!!.className)
        assertEquals(setOf(LinkImportHandoff.EXTRA_ID), next.extras!!.keySet())
        val admitted = requireNotNull(LinkImportHandoff.consumeConfirmed(next, app, activity.taskId))
        assertEquals("ABCD-EF23", (admitted.candidate as LinkImportCoordinator.Candidate.Pairing).code)
        assertNull(LinkImportHandoff.consumeConfirmed(next, app, activity.taskId))
        assertEquals(before, app.container.serverRegistry.capture())
        controller.pause().stop().destroy()
    }

    @Test fun originalEmptyProfileIncarnationCannotAuthorizeAnImportAfterClearOrTimeout() {
        val candidate = requireNotNull(LinkImportCoordinator.parseExternal(pairUrl))
        val owner = ownerFor(candidate)
        val id = LinkImportHandoff.putConfirmed(LinkImportHandoff.Prepared(candidate, owner))
        val fixture = insertFixture(Connection(origin, "replacement", "fixture-token"))
        assertFalse(owner.current(app))
        assertNull(LinkImportHandoff.consumeConfirmed(Intent().putExtra(LinkImportHandoff.EXTRA_ID, id), app))
        fixture.remove()
        val fresh = ownerFor(candidate)
        val expired = LinkImportHandoff.putConfirmed(LinkImportHandoff.Prepared(candidate, fresh))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        assertNull(LinkImportHandoff.consumeConfirmed(Intent().putExtra(LinkImportHandoff.EXTRA_ID, expired), app))
    }

    @Test fun exactCredentialCasAndRetirementCannotRetargetAnImportOwner() {
        val original = Connection(origin, "owned fixture", "fixture-token")
        val fixture = insertFixture(original)
        val staleAddress = fixture.envelope(NavigationTarget(NavigationTargetKind.SERVER_HOME))
        val previous = ownerFor(requireNotNull(LinkImportCoordinator.parseExternal(pairUrl)))
        val replacement = Connection(origin, "owned successor", "successor-token")
        val result = fixture.replaceCredential(replacement)
        val successor = LegacyFixtureDependencies.captureCommittedSuccessor(
            app.container, fixture, result, replacement,
        )
        assertFalse("A committed credential CAS retires the original import witness", previous.current(app))
        assertSame("The committed successor retains the exact replaced endpoint", replacement, successor.record.activeConnection)
        assertEquals("The old saved address refuses after the credential CAS",
            DestinationRefusal.CredentialReplaced,
            (staleAddress.resolve(app.container.serverRegistry) as DestinationResolution.Refused).reason)
        val successorAddress = successor.envelope(NavigationTarget(NavigationTargetKind.SERVER_HOME))
        val resolved = (successorAddress.resolve(app.container.serverRegistry) as DestinationResolution.Resolved).destination
        assertEquals("Only the CAS result's exact saved identity resolves", successor.serverId, resolved.serverId)
        assertEquals("The resolved address carries the successor incarnation", successor.credentialIncarnation,
            resolved.currentCredentialIncarnation)
        assertNull("A successor cannot authorize pairing against a different endpoint", LinkImportCoordinator.parse(
            "https://other.example/settings?pair=ABCD-EF23", replacement))
        removeAndAwaitCleanup(successor)
        assertNull("Removal leaves no saved owner at the retired endpoint",
            app.container.serverRegistry.capture().records.singleOrNull { it.normalizedBaseUrl == origin })
    }

    @Test fun cancellingQrPickerClearsThePreviousReviewWithoutDecodingOrNavigating() {
        val controller = Robolectric.buildActivity(LinkImportActivity::class.java).create().start().resume()
        val activity = controller.get()
        try {
            val field = activity.findViewById<EditText>(R.id.link_import_input)
            val proceed = activity.findViewById<android.view.View>(R.id.link_import_continue)
            val status = activity.findViewById<TextView>(R.id.link_import_status)
            field.setText(pairUrl)
            activity.findViewById<android.view.View>(R.id.link_import_review).performClick()
            assertTrue(proceed.isEnabled && status.text.isNotBlank())
            var decoded = false
            activity.qrDecoderForTests = { decoded = true; pairUrl }
            assertTrue(activity.findViewById<android.view.View>(R.id.link_import_qr).performClick())
            val request = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(activity).nextStartedActivity.action)
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_CANCELED, null))
            shadowOf(activity.mainLooper).idle()
            assertFalse(decoded)
            assertFalse(proceed.isEnabled)
            assertEquals("", field.text.toString())
            assertEquals("", status.text.toString())
            assertNull(shadowOf(activity).nextStartedActivity)
            field.setText(pairUrl)
            activity.findViewById<android.view.View>(R.id.link_import_review).performClick()
            assertTrue("A fresh review remains available after cancelling", proceed.isEnabled)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun replacingThenCancellingQrPickerRejectsAnEarlierDelayedDecode() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val controller = Robolectric.buildActivity(LinkImportActivity::class.java).create().start().resume()
        val held = CompletableDeferred<String>()
        try {
            val activity = controller.get()
            var entered = false
            activity.qrDecoderForTests = { entered = true; withContext(NonCancellable) { held.await() } }
            fun pick(): Int {
                assertTrue(activity.findViewById<android.view.View>(R.id.link_import_qr).performClick())
                val request = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(activity).nextStartedActivity.action)
                return request.requestCode
            }
            assertTrue(activity.activityResultRegistry.dispatchResult(pick(), Activity.RESULT_OK,
                Intent().setData(Uri.parse("content://owned-qr/fixture.png"))))
            runCurrent()
            assertTrue(entered)
            assertTrue(activity.activityResultRegistry.dispatchResult(pick(), Activity.RESULT_CANCELED, null))
            held.complete(pairUrl)
            runCurrent()
            assertFalse(activity.findViewById<android.view.View>(R.id.link_import_continue).isEnabled)
            assertEquals("", activity.findViewById<TextView>(R.id.link_import_status).text.toString())
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            held.complete(pairUrl)
            controller.pause().stop().destroy()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun editingOrStoppingActualPreviewClearsItsAdmissionAndNeverSavesThePairingUri() {
        val controller = Robolectric.buildActivity(LinkImportActivity::class.java).create().start().resume()
        val activity = controller.get()
        val field = activity.findViewById<EditText>(R.id.link_import_input)
        val review = activity.findViewById<android.view.View>(R.id.link_import_review)
        val proceed = activity.findViewById<android.view.View>(R.id.link_import_continue)
        field.setText(pairUrl); review.performClick(); assertTrue(proceed.isEnabled)
        field.setText("https://other.example/"); assertFalse(proceed.isEnabled)
        field.setText(pairUrl); review.performClick(); assertTrue(proceed.isEnabled)
        val saved = Bundle(); controller.saveInstanceState(saved)
        assertFalse(saved.toString().contains("ABCD-EF23"))
        controller.pause().stop()
        assertFalse(proceed.isEnabled); assertEquals("", field.text.toString())
        assertNull(shadowOf(activity).nextStartedActivity)
        controller.destroy()
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun actualQrImageDecodesOfficialPairingUrlAndOversizedBytesAreRefused() {
        val matrix = QRCodeWriter().encode(pairUrl, BarcodeFormat.QR_CODE, 256, 256)
        val pixels = IntArray(256 * 256) { index -> if (matrix[index % 256, index / 256]) Color.BLACK else Color.WHITE }
        val bitmap = Bitmap.createBitmap(pixels, 256, 256, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().also { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        bitmap.recycle()
        val decoded = LinkImportQr.decode(bytes)
        assertEquals(pairUrl, decoded)
        assertTrue(LinkImportCoordinator.parse(decoded, null) is LinkImportCoordinator.Candidate.Pairing)
        assertThrows(IllegalArgumentException::class.java) { LinkImportQr.decode(ByteArray(LinkImportQr.MAX_IMAGE_BYTES + 1)) }
        assertThrows(IllegalArgumentException::class.java) { LinkImportQr.decode(byteArrayOf(1, 2, 3)) }
    }

    @Test fun malformedCallbackNeverFallsThroughToImportEvenWithValidSharedPairingText() {
        val controller = Robolectric.buildActivity(OpenLinkActivity::class.java,
            Intent(Intent.ACTION_SEND).setDataAndType(Uri.parse("com.lateapex.collie:/oauth2redirect?code=private"), "text/plain").putExtra(Intent.EXTRA_TEXT, pairUrl)).create()
        assertNull(shadowOf(controller.get()).nextStartedActivity)
        assertNull(controller.get().intent.data)
        assertFalse(controller.get().intent.hasExtra(Intent.EXTRA_TEXT))
        controller.destroy()
    }

    @Test fun zeroProgressQrProviderIsClosedAndRefusedWithoutSpinning() {
        var reads = 0
        var closed = false
        val stream = object : InputStream() {
            override fun read(): Int = 0
            override fun read(buffer: ByteArray, offset: Int, count: Int): Int { ++reads; return 0 }
            override fun close() { closed = true }
        }
        assertThrows(IOException::class.java) { LinkImportQr.readProvider { stream } }
        assertEquals(33, reads)
        assertTrue(closed)
    }

    @Test fun blockedQrProviderTimesOutCancelsAndRetainsItsSharedSlotUntilCleanupFinishes() {
        val initial = DocumentAttachment.availableProviderSlots()
        assertTrue(initial > 0)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        var control: DocumentAttachment.ProviderReadControl? = null
        fun awaitRelease() {
            while (release.count > 0) {
                try { release.await() } catch (_: InterruptedException) { /* Deliberately hostile provider. */ }
            }
        }
        val stream = object : InputStream() {
            override fun read(): Int { awaitRelease(); return -1 }
            override fun read(buffer: ByteArray, offset: Int, count: Int): Int = read()
            override fun close() { closed.countDown(); awaitRelease() }
        }
        try {
            val started = System.nanoTime()
            assertThrows(IOException::class.java) { LinkImportQr.readProvider(timeoutMs = 100) { original -> control = original; stream } }
            assertTrue("The caller must return within a bounded provider deadline", System.nanoTime() - started < 2_000_000_000L)
            assertTrue(closed.await(1, TimeUnit.SECONDS))
            assertTrue(requireNotNull(control).signal.isCanceled)
            assertEquals("Noncooperating close/read must retain its original shared worker slot", initial - 1, DocumentAttachment.availableProviderSlots())
        } finally { release.countDown() }
        val deadline = System.nanoTime() + 2_000_000_000L
        while (DocumentAttachment.availableProviderSlots() < initial && System.nanoTime() < deadline) Thread.yield()
        assertEquals(initial, DocumentAttachment.availableProviderSlots())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun heldQrResultCannotPublishAfterStopOrExactSavedOwnerRetirement() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for (stop in listOf(true, false)) {
                val controller = Robolectric.buildActivity(LinkImportActivity::class.java).create().start().resume()
                val activity = controller.get()
                val held = CompletableDeferred<String>()
                var entered = false
                activity.qrDecoderForTests = { entered = true; withContext(NonCancellable) { held.await() } }
                assertTrue(activity.findViewById<android.view.View>(R.id.link_import_qr).performClick())
                val request = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(activity).nextStartedActivity.action)
                assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
                    Intent().setData(Uri.parse("content://owned-qr/fixture.png"))))
                runCurrent(); assertTrue("The original QR decoder must actually be held", entered)
                if (stop) {
                    assertFalse("The held result has not published a preview yet",
                        activity.findViewById<android.view.View>(R.id.link_import_continue).isEnabled)
                    controller.pause().stop()
                }
                val qrFixture = if (stop) null else insertFixture(Connection(origin, "QR owner", "fixture-token"))
                held.complete(pairUrl); runCurrent()
                if (!stop) {
                    assertTrue("The decoded QR reaches a reviewed exact owner", activity.findViewById<android.view.View>(R.id.link_import_continue).isEnabled)
                    removeAndAwaitCleanup(requireNotNull(qrFixture)) { runCurrent() }
                    runCurrent()
                    shadowOf(activity.mainLooper).idle()
                    awaitPreviewRetired(activity)
                }
                shadowOf(activity.mainLooper).idle()
                assertFalse(activity.findViewById<android.view.View>(R.id.link_import_continue).isEnabled)
                assertEquals("", activity.findViewById<EditText>(R.id.link_import_input).text.toString())
                assertFalse(activity.findViewById<TextView>(R.id.link_import_status).text.contains("ABCD-EF23"))
                assertNull(shadowOf(activity).nextStartedActivity)
                if (stop) {
                    controller.start().resume(); runCurrent()
                    assertFalse("A result arriving after stop cannot restore Continue", activity.findViewById<android.view.View>(R.id.link_import_continue).isEnabled)
                    assertEquals("A late result cannot restore its private URI", "", activity.findViewById<EditText>(R.id.link_import_input).text.toString())
                    assertFalse("A late result does not expose the one-time code", activity.findViewById<TextView>(R.id.link_import_status).text.contains("ABCD-EF23"))
                    assertNull("A late result cannot navigate after the Activity resumes", shadowOf(activity).nextStartedActivity)
                }
                controller.pause().stop().destroy()
            }
        } finally { Dispatchers.resetMain() }
    }


    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.awaitPreviewRetired(activity: LinkImportActivity) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val continueButton = activity.findViewById<android.view.View>(R.id.link_import_continue)
        while (continueButton.isEnabled && System.nanoTime() < deadline) {
            runCurrent()
            shadowOf(activity.mainLooper).idle()
            if (continueButton.isEnabled) Thread.sleep(5)
        }
        assertFalse("The exact saved-owner retirement callback clears the held QR preview", continueButton.isEnabled)
    }

    private fun removeAndAwaitCleanup(owner: SavedFixtureOwner, pump: () -> Unit = {}) {
        var result = owner.remove()
        assertNull("Removal must immediately retire the reviewed owner", app.container.serverRegistry.find(owner.serverId))
        // Cleanup can still be awaiting acknowledgments. Only retry the original receipt.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (result is SavedServerRemovalResult.Pending && System.nanoTime() < deadline) {
            assertEquals(owner.serverId, result.status.serverId)
            pump()
            shadowOf(app.mainLooper).idle()
            Thread.sleep(5)
            result = app.container.serverRemovalCoordinator.retry(result.status.operationId)
        }
        val step = (result as? SavedServerRemovalResult.Pending)?.status?.pendingStep
        assertTrue("Original cleanup must complete (${result.javaClass.simpleName}, $step)",
            result is SavedServerRemovalResult.Completed)
    }

    private fun insertFixture(connection: Connection): SavedFixtureOwner =
        LegacyFixtureDependencies.captureOwner(app.container, connection).also(fixtureOwners::add)

    private fun ownerFor(candidate: LinkImportCoordinator.Candidate): LinkImportOwner {
        val activity = Robolectric.buildActivity(LinkImportActivity::class.java).create().get()
        return try { requireNotNull(LinkImportOwner.captureFor(app, candidate, activity)) }
        finally { activity.finish() }
    }
}
