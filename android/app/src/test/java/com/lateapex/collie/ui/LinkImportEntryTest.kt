package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.data.ServerRegistryRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Activity-entry coverage for the confirmed opaque-link handoff. */
@RunWith(RobolectricTestRunner::class)
class LinkImportEntryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app get() = context.applicationContext as CollieApplication
    private val origin = CollieOrigin("https://collie.example/completion/")
    private val pairingUrl = "https://collie.example/completion/settings?pair=ABCD-EF23"
    private val navigationUrl = "https://collie.example/completion/pane/w1%3Ap2?h=peer&s=work"
    private val fixtureOwners = mutableListOf<SavedFixtureOwner>()

    @Before
    fun clearOwner() {
        LegacyFixtureDependencies.arm(app.container)
        fixtureOwners.clear()
    }

    @After
    fun clearOwnerAfterTest() {
        fixtureOwners.asReversed().forEach { runCatching { it.remove() } }
        fixtureOwners.clear()
        LegacyFixtureDependencies.close(app.container)
    }

    @Test
    fun confirmedNavigationOpensExactNativePaneAndItsOpaqueGrantIsOneUse() {
        val connection = seedConnection(paired = true)
        val committedBefore = app.container.serverRegistry.capture()
        val owner = ownerFor(requireNotNull(LinkImportCoordinator.parseExternal(navigationUrl)))
        val candidate = requireNotNull(LinkImportCoordinator.parse(navigationUrl, connection))
            as LinkImportCoordinator.Candidate.Navigation
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, owner))
        val previewController = Robolectric.buildActivity(
            LinkImportActivity::class.java,
            LinkImportActivity.intent(app).putExtra(LinkImportHandoff.EXTRA_ID, previewId),
        ).create().start().resume()
        val preview = previewController.get()
        assertTrue("The exact saved destination still requires Continue",
            preview.findViewById<View>(R.id.link_import_continue).performClick())
        val incoming = shadowOf(preview).nextStartedActivity
        assertEquals("Continue passes only the opaque grant", setOf(LinkImportHandoff.EXTRA_ID), incoming.extras?.keySet())
        val id = requireNotNull(incoming.getStringExtra(LinkImportHandoff.EXTRA_ID))

        val controller = Robolectric.buildActivity(DashboardActivity::class.java, incoming).create()
        val activity = controller.get()
        assertFalse("Main consumes the opaque confirmation extra", activity.intent.hasExtra(LinkImportHandoff.EXTRA_ID))
        assertNull("The imported navigation URL is never left on the Activity intent", activity.intent.data)
        val paneIntent = shadowOf(activity).nextStartedActivity
        assertEquals(PaneActivity::class.java.name, paneIntent.component?.className)
        val paneAddress = (ServerNavigationEnvelope.fromIntent(paneIntent) as NavigationDecodeResult.Valid).envelope
        assertEquals("The exact imported pane is carried in the saved-owner route", NavigationTargetKind.PANE, paneAddress.target.kind)
        assertEquals("w1:p2", paneAddress.target.subjectId)
        assertEquals(Scope("peer", "work"), paneAddress.target.scope)
        assertEquals("w1:p2", paneIntent.getStringExtra(PaneActivity.EXTRA_TITLE))
        assertNull("Native pane intent carries no raw link URI", paneIntent.data)
        assertFalse("Native pane intent carries no imported URL string", paneIntent.extras?.toString()?.contains(navigationUrl) == true)
        assertSame("Navigation preserves the exact installed pairing", connection, requireNotNull(app.container.serverRegistry.find(owner.serverId!!)).activeConnection)
        assertEquals("Navigation leaves durable connection custody unchanged", committedBefore, app.container.serverRegistry.capture())

        controller.newIntent(Intent(context, DashboardActivity::class.java).putExtra(LinkImportHandoff.EXTRA_ID, id))
        assertNull("Replaying a consumed grant cannot start a second navigation", shadowOf(activity).nextStartedActivity)
        assertNull("Replayed opaque ID has no private URL fallback", activity.intent.data)
        assertSame(connection, requireNotNull(app.container.serverRegistry.find(owner.serverId!!)).activeConnection)
        previewController.pause().stop().destroy()
    }

    @Test
    fun confirmedNavigationOwnerCaptureWorksWithAnActivePaneAndConsumesBeforeNavigationRetiresIt() {
        val connection = seedConnection(paired = true)
        val savedOwner = requireNotNull(LegacyFixtureDependencies.ownerFor(app.container, connection))
        val dashboardIntent = savedOwner.envelope(NavigationTarget(NavigationTargetKind.SERVER_HOME))
            .putOn(Intent(context, DashboardActivity::class.java))
        val dashboardController = Robolectric.buildActivity(DashboardActivity::class.java, dashboardIntent).create().start().resume()
        val dashboard = dashboardController.get()
        val repository = LegacyFixtureDependencies.activityBoundRepository(app.container, savedOwner, dashboard)
        repository.selectSubject(Scope(), "w1:p1")
        val activePaneActor = requireNotNull(repository.readContext())
        assertEquals("The fixture starts with an active pane subject", "w1:p1", activePaneActor.key.subjectIdentity)

        // Capturing this saved owner remains independent of the lane's active pane subject.
        val owner = ownerFor(requireNotNull(LinkImportCoordinator.parseExternal(navigationUrl)))
        assertTrue("The owner remains current while a pane is selected", owner.current(app))
        assertTrue("The pane actor itself is current before handoff", repository.isCurrent(activePaneActor))
        val candidate = requireNotNull(LinkImportCoordinator.parse(navigationUrl, connection))
            as LinkImportCoordinator.Candidate.Navigation
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, owner))
        val previewController = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(app).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).create().start().resume()
        val preview = previewController.get()
        assertTrue(preview.findViewById<View>(R.id.link_import_continue).performClick())
        val activity = Robolectric.buildActivity(DashboardActivity::class.java,
            shadowOf(preview).nextStartedActivity).create().get()

        val paneIntent = shadowOf(activity).nextStartedActivity
        assertEquals("The confirmed grant is consumed before native navigation changes the actor",
            PaneActivity::class.java.name, paneIntent.component?.className)
        val paneAddress = (ServerNavigationEnvelope.fromIntent(paneIntent) as NavigationDecodeResult.Valid).envelope
        assertEquals("The exact imported pane is carried in the saved-owner route", NavigationTargetKind.PANE, paneAddress.target.kind)
        assertEquals("w1:p2", paneAddress.target.subjectId)
        assertEquals(Scope("peer", "work"), paneAddress.target.scope)
        assertEquals("w1:p2", paneIntent.getStringExtra(PaneActivity.EXTRA_TITLE))
        assertSame("The connection owner survives navigation", connection, requireNotNull(app.container.serverRegistry.find(owner.serverId!!)).activeConnection)
        previewController.pause().stop().destroy()
        dashboardController.pause().stop().destroy()
    }

    @Test
    fun previewNavigationCannotOpenMainOrNavigateBeforeContinue() {
        val connection = seedConnection(paired = true)
        val owner = ownerFor(requireNotNull(LinkImportCoordinator.parseExternal(navigationUrl)))
        val candidate = requireNotNull(LinkImportCoordinator.parse(navigationUrl, connection))
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, owner))
        val previewController = Robolectric.buildActivity(
            LinkImportActivity::class.java,
            LinkImportActivity.intent(app).putExtra(LinkImportHandoff.EXTRA_ID, previewId),
        ).create().start().resume()
        val preview = previewController.get()
        assertTrue("A parsed navigation preview requires the explicit Continue action", preview.findViewById<View>(R.id.link_import_continue).isEnabled)
        assertNull("Rendering a preview does not navigate", shadowOf(preview).nextStartedActivity)

        // A distinct, still-pending preview capability presented directly to Main still lacks
        // confirmed authority; this exercises the handoff's grant type rather than replay alone.
        val mainPreviewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, owner))
        val hostileMain = Robolectric.buildActivity(
            DashboardActivity::class.java,
            Intent(context, DashboardActivity::class.java).putExtra(LinkImportHandoff.EXTRA_ID, mainPreviewId),
        ).create().get()
        assertNull("Main refuses a preview-only grant", shadowOf(hostileMain).nextStartedActivity)
        assertFalse("Main consumes and removes the rejected opaque ID", hostileMain.intent.hasExtra(LinkImportHandoff.EXTRA_ID))
        assertNull("Rejected preview has no raw URI to fall back to", hostileMain.intent.data)
        assertSame("Rejected preview cannot replace the configured owner", connection, requireNotNull(app.container.serverRegistry.find(owner.serverId!!)).activeConnection)
        previewController.pause().stop().destroy()
    }

    @Test
    fun unknownPairingContinueOpensIsolatedAddFormWithoutPairingOrPersistingCredentials() {
        assertNull("Test begins without a saved owner at the imported origin", savedRecord())
        val committedBefore = app.container.serverRegistry.capture()
        val owner = ownerFor(requireNotNull(LinkImportCoordinator.parseExternal(pairingUrl)))
        val candidate = requireNotNull(LinkImportCoordinator.parse(pairingUrl, null))
            as LinkImportCoordinator.Candidate.Pairing
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, owner))
        val previewController = Robolectric.buildActivity(
            LinkImportActivity::class.java,
            LinkImportActivity.intent(app).putExtra(LinkImportHandoff.EXTRA_ID, previewId),
        ).create().start().resume()
        val preview = previewController.get()
        assertNull("Pairing code is not submitted from the local preview", savedRecord())
        assertTrue("Explicit Continue is available only after preview confirmation", preview.findViewById<View>(R.id.link_import_continue).isEnabled)
        assertTrue("Pairing continues through the actual preview button", preview.findViewById<View>(R.id.link_import_continue).performClick())
        val mainIntent = shadowOf(preview).nextStartedActivity
        assertEquals(DashboardActivity::class.java.name, mainIntent.component?.className)
        assertEquals("Only the opaque handoff capability crosses into Main", setOf(LinkImportHandoff.EXTRA_ID), mainIntent.extras?.keySet())
        assertNull("Pairing handoff includes no raw URL", mainIntent.data)
        assertFalse("Pairing handoff extras do not contain the one-time code", mainIntent.extras.toString().contains(candidate.code))

        val mainController = Robolectric.buildActivity(DashboardActivity::class.java, mainIntent).create()
        val main = mainController.get()
        val pairingIntent = shadowOf(main).nextStartedActivity
        assertEquals("An unknown reviewed endpoint enters isolated Add pairing", ServerPairingActivity::class.java.name,
            pairingIntent.component?.className)
        assertEquals("Only inert pairing route provenance crosses the Activity boundary", setOf(
            ServerPairingActivity.EXTRA_MODE,
            ServerPairingActivity.EXTRA_NAVIGATION_REVISION,
            ServerPairingActivity.EXTRA_IMPORT_TICKET,
        ), pairingIntent.extras?.keySet())
        assertFalse("Pairing intent does not carry the imported code", pairingIntent.extras.toString().contains(candidate.code))
        assertNull("Pairing intent does not carry the raw URL", pairingIntent.data)
        assertNull("Unknown import never saves a connection", savedRecord())
        assertNull("Main consumes the opaque handoff instead of retaining the raw URI", main.intent.data)
        assertNull("Main retains no clip-data copy of the imported URL", main.intent.clipData)
        assertFalse("Main removes the handoff capability after consuming it", main.intent.hasExtra(LinkImportHandoff.EXTRA_ID))
        assertFalse("Main has no raw pairing URL extra", main.intent.extras?.toString()?.contains(pairingUrl) == true)
        val pairingController = Robolectric.buildActivity(ServerPairingActivity::class.java, pairingIntent).create().start().resume()
        val pairing = pairingController.get()
        val form = pairing.findViewById<android.view.ViewGroup>(android.R.id.content)
        val originField = requireNotNull(form.findViewWithTag<EditText>("server-origin"))
        val code = requireNotNull(form.findViewWithTag<EditText>("pairing-code"))
        assertEquals("The reviewed normalized origin is shown only in the isolated pairing form", origin.value,
            originField.text.toString())
        assertEquals("The reviewed code is prefilled only in the isolated pairing form", candidate.code, code.text.toString())
        assertFalse("The one-time code is excluded from view-state persistence", code.isSaveEnabled)
        assertNull("Opening the form does not automatically submit or navigate", shadowOf(pairing).nextStartedActivity)
        assertNull("Editing the origin cannot create a saved owner", savedRecord())
        originField.setText("https://other.example/completion/")
        assertEquals("Editing the reviewed origin clears its one-time code", "", code.text.toString())
        assertNull("Editing the imported origin does not configure a connection", savedRecord())

        val saved = Bundle()
        pairingController.saveInstanceState(saved)
        assertFalse("Saved view state contains no one-time pairing code", saved.toString().contains(candidate.code))
        assertFalse("Saved view state contains no imported URL", saved.toString().contains(pairingUrl))
        assertNull("Saving the prefill does not persist a pairing", savedRecord())
        assertEquals("Prefill and state saving leave durable connection custody unchanged", committedBefore,
            app.container.serverRegistry.capture())
        previewController.pause().stop().destroy()
        mainController.pause().stop().destroy()
        pairingController.pause().stop().destroy()
    }

    @Test
    fun unknownPairingNeverPrefillsAndCannotRegainAuthorityAfterRegistryChange() {
        val owner = ownerFor(requireNotNull(LinkImportCoordinator.parseExternal(pairingUrl)))
        val candidate = requireNotNull(LinkImportCoordinator.parse(pairingUrl, null))
            as LinkImportCoordinator.Candidate.Pairing
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, owner))
        val previewController = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(app).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).create().start().resume()
        val preview = previewController.get()
        assertTrue("Unknown endpoints also require explicit Continue",
            preview.findViewById<View>(R.id.link_import_continue).performClick())
        val mainController = Robolectric.buildActivity(DashboardActivity::class.java,
            shadowOf(preview).nextStartedActivity).create()
        val main = mainController.get()
        val pairingIntent = shadowOf(main).nextStartedActivity
        assertEquals(ServerPairingActivity::class.java.name, pairingIntent.component?.className)
        val pairingController = Robolectric.buildActivity(ServerPairingActivity::class.java, pairingIntent).create().start().resume()
        val pairing = pairingController.get()
        val form = pairing.findViewById<android.view.ViewGroup>(android.R.id.content)
        val originField = requireNotNull(form.findViewWithTag<EditText>("server-origin"))
        val code = requireNotNull(form.findViewWithTag<EditText>("pairing-code"))
        assertEquals(origin.value, originField.text.toString())
        assertEquals(candidate.code, code.text.toString())

        // Simulate a saved owner arriving while this screen still holds an unknown-origin grant.
        // The grant must not attach itself to the new owner or initiate pairing.
        val replacement = Connection(origin, "Replacement fixture", "fixture-token")
        val replacementFixture = trackConnection(replacement)
        assertFalse("The original empty-owner witness expires when a connection is committed", owner.current(app))
        shadowOf(pairing.mainLooper).idle()
        assertEquals("Registry change clears the reviewed code", "", code.text.toString())
        assertEquals("Registry change clears the imported origin", "", originField.text.toString())
        assertSame("Unknown import does not replace or mutate the new owner", replacement,
            requireNotNull(app.container.serverRegistry.find(replacementFixture.serverId)).activeConnection)
        assertNull("Retirement does not trigger an automatic pair or navigation", shadowOf(main).nextStartedActivity)
        pairingController.pause().stop().destroy()
        mainController.pause().stop().destroy()
        previewController.pause().stop().destroy()
    }

    @Test
    fun sameOriginConfirmedPairingUsesOpaqueRepairHandoffAndOnlyPrefills() {
        val connection = seedConnection(paired = true)
        val committedBefore = app.container.serverRegistry.capture()
        val owner = ownerFor(requireNotNull(LinkImportCoordinator.parseExternal(pairingUrl)))
        val candidate = requireNotNull(LinkImportCoordinator.parse(pairingUrl, connection))
            as LinkImportCoordinator.Candidate.Pairing
        assertEquals("Pairing import is bound to the exact already-configured origin", origin, candidate.origin)
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, owner))
        val previewController = Robolectric.buildActivity(
            LinkImportActivity::class.java,
            LinkImportActivity.intent(app).putExtra(LinkImportHandoff.EXTRA_ID, previewId),
        ).create().start().resume()
        val preview = previewController.get()
        assertTrue("Same-origin pairing still requires explicit Continue", preview.findViewById<View>(R.id.link_import_continue).performClick())
        val mainIntent = shadowOf(preview).nextStartedActivity
        assertEquals(DashboardActivity::class.java.name, mainIntent.component?.className)

        val main = Robolectric.buildActivity(DashboardActivity::class.java, mainIntent).create().get()
        val pairingIntent = shadowOf(main).nextStartedActivity
        assertEquals(ServerPairingActivity::class.java.name, pairingIntent.component?.className)
        assertEquals("Repair route carries only the saved owner witness and opaque import ticket", setOf(
            ServerPairingActivity.EXTRA_MODE,
            ServerPairingActivity.EXTRA_SERVER_ID,
            ServerPairingActivity.EXTRA_NAVIGATION_REVISION,
            ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_REVISION,
            ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION,
            ServerPairingActivity.EXTRA_IMPORT_TICKET,
        ), pairingIntent.extras?.keySet())
        assertFalse("Repair intent never receives the raw one-time code", pairingIntent.extras.toString().contains(candidate.code))
        assertNull("Repair intent never receives the raw link URI", pairingIntent.data)

        val pairingController = Robolectric.buildActivity(ServerPairingActivity::class.java, pairingIntent).create().start().resume()
        val pairing = pairingController.get()
        val form = pairing.findViewById<android.view.ViewGroup>(android.R.id.content)
        val code = requireNotNull(form.findViewWithTag<EditText>("pairing-code"))
        assertEquals("Same-origin confirmed code prefills the exact saved owner's repair form", candidate.code, code.text.toString())
        assertFalse("One-time pairing code is excluded from view-state saving", code.isSaveEnabled)
        assertTrue("The user retains an explicit enabled Pair action", requireNotNull(form.findViewWithTag<View>("submit")).isEnabled)
        assertNull("Prefilling never submits or navigates", shadowOf(pairing).nextStartedActivity)
        assertSame("Repair prefill leaves the original read-only connection unchanged", connection,
            requireNotNull(app.container.serverRegistry.find(owner.serverId!!)).activeConnection)
        assertFalse("Pairing Activity consumes the opaque ticket", pairing.intent.hasExtra(ServerPairingActivity.EXTRA_IMPORT_TICKET))
        assertFalse("Pairing Activity keeps no raw code in its intent", pairing.intent.extras?.toString()?.contains(candidate.code) == true)
        assertNull("Prefilling Repair never auto-navigates to a pairing result", shadowOf(pairing).nextStartedActivity)
        val saved = Bundle()
        pairingController.saveInstanceState(saved)
        assertFalse("Pairing saved state contains no one-time pairing code", saved.toString().contains(candidate.code))
        assertFalse("Pairing saved state contains no imported URL", saved.toString().contains(pairingUrl))
        assertSame("Saving the repair prefill does not pair or replace the owner", connection,
            requireNotNull(app.container.serverRegistry.find(owner.serverId!!)).activeConnection)
        assertEquals("Repair prefill and state saving leave durable connection custody unchanged", committedBefore,
            app.container.serverRegistry.capture())

        previewController.pause().stop().destroy()
        pairingController.pause().stop().destroy()
    }

    private fun seedConnection(paired: Boolean): Connection {
        // Saved registry owners represent usable paired connections; legacy unpaired profiles
        // remain in migration-only fixtures and cannot authorize a saved-server import.
        require(paired)
        val connection = Connection(origin, "Link-import fixture", "fixture-token")
        val fixture = trackConnection(connection)
        assertSame(connection, fixture.record.activeConnection)
        return connection
    }

    private fun trackConnection(connection: Connection): SavedFixtureOwner =
        LegacyFixtureDependencies.captureOwner(app.container, connection).also(fixtureOwners::add)

    private fun savedRecord(): ServerRegistryRecord? =
        app.container.serverRegistry.capture().records.singleOrNull { it.normalizedBaseUrl == origin }

    private fun ownerFor(candidate: LinkImportCoordinator.Candidate): LinkImportOwner {
        val activity = Robolectric.buildActivity(LinkImportActivity::class.java).create().get()
        return try { requireNotNull(LinkImportOwner.captureFor(app, candidate, activity)) }
        finally { activity.finish() }
    }
}
