package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.ViewGroup
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.R
import com.lateapex.collie.SavedPairingCompositionApplication
import com.lateapex.collie.EmptySavedPairingCompositionApplication
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.network.OriginValidator
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import mockwebserver3.RecordedRequest
import java.util.UUID

/** End-to-end Activity coverage from an explicitly confirmed import to the isolated pairing form. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SavedPairingCompositionApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LinkImportPairingIntegrationTest {
    private val app get() = ApplicationProvider.getApplicationContext<SavedPairingCompositionApplication>()
    private val context get() = app as Context

    @After fun closeFixture() {
        app.container.pairingAttemptMarkerStore.beforeCommitForTesting = {}
        app.https.close()
    }

    @Test fun unknownPairingUsesOnlyReviewedCandidateAfterExplicitSubmitAndScrubsOnEditAndStop() {
        val graph = app.container
        assertTrue(graph.savedServerManagementEnabled)
        val selected = graph.serverRegistry.capture().records.single()
        val beforeSelection = graph.dashboardNavigation.capture()
        if (beforeSelection.selection != DashboardSelection.OneServer(selected.serverId)) {
            assertTrue(graph.dashboardNavigation.select(beforeSelection.revision,
                DashboardSelection.OneServer(selected.serverId)) is com.lateapex.collie.data.NavigationMutationResult.Committed)
        }
        val originalNavigation = graph.dashboardNavigation.capture()
        assertEquals(DashboardSelection.OneServer(selected.serverId), originalNavigation.selection)
        val target = app.https.endpoints[1]
        val source = "${target.baseUrl}settings?pair=ABCD-EF23"
        val candidate = requireNotNull(LinkImportCoordinator.parseExternal(source))
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, null))
        val previewController = Robolectric.buildActivity(
            LinkImportActivity::class.java,
            LinkImportActivity.intent(context).putExtra(LinkImportHandoff.EXTRA_ID, previewId),
        ).setup()
        val preview = previewController.get()
        assertTrue("Unknown server import is visibly reviewed",
            preview.findViewById<android.widget.TextView>(R.id.link_import_status).text.toString().contains(candidate.origin.value))
        assertEquals(0, target.server.requestCount)
        assertTrue(preview.findViewById<android.view.View>(R.id.link_import_continue).performClick())
        val mainIntent = shadowOf(preview).nextStartedActivity
        assertEquals(setOf(LinkImportHandoff.EXTRA_ID), mainIntent.extras?.keySet())
        assertFalse(mainIntent.extras.toString().contains("ABCD-EF23"))
        assertNull(mainIntent.data)

        // A competing destination on the same entry cannot discard the user-confirmed import.
        ServerNavigationEnvelope(selected.serverId,
            NavigationTarget(NavigationTargetKind.SERVER_HOME,
                com.lateapex.collie.domain.Scope()),
            selected.credentialIncarnationId).putOn(mainIntent)
        val mainController = Robolectric.buildActivity(DashboardActivity::class.java, mainIntent).create()
        val main = mainController.get()
        assertFalse("The competing address is scrubbed after the confirmed import wins",
            main.intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION))
        val pairingIntent = shadowOf(main).nextStartedActivity
        assertEquals(ServerPairingActivity::class.java.name, pairingIntent.component?.className)
        assertEquals("Only opaque ticket and inert route provenance cross into the form", setOf(
            ServerPairingActivity.EXTRA_MODE,
            ServerPairingActivity.EXTRA_NAVIGATION_REVISION,
            ServerPairingActivity.EXTRA_IMPORT_TICKET,
        ), pairingIntent.extras?.keySet())
        assertEquals("The original reviewed navigation revision is carried without sampling later selection",
            originalNavigation.revision,
            pairingIntent.getLongExtra(ServerPairingActivity.EXTRA_NAVIGATION_REVISION, -1L))
        assertFalse(pairingIntent.extras.toString().contains("ABCD-EF23"))
        assertFalse(pairingIntent.extras.toString().contains(source))

        val replayIntent = Intent(pairingIntent)
        val pairingController = Robolectric.buildActivity(ServerPairingActivity::class.java, pairingIntent).setup()
        val pairing = pairingController.get()
        val root = pairing.findViewById<ViewGroup>(android.R.id.content)
        val origin = requireNotNull(root.findViewWithTag<EditText>("server-origin"))
        val code = requireNotNull(root.findViewWithTag<EditText>("pairing-code"))
        assertEquals(target.baseUrl, origin.text.toString())
        assertEquals("ABCD-EF23", code.text.toString())
        assertFalse("Import is preview-only until explicit Pair", target.server.requestCount > 0)
        assertEquals(0, app.https.endpoints[0].server.requestCount)
        val state = Bundle()
        pairingController.saveInstanceState(state)
        assertFalse("The imported code never enters saved Activity state", state.toString().contains("ABCD-EF23"))
        assertFalse("The candidate URL never enters saved Activity state", state.toString().contains(source))

        val replay = Robolectric.buildActivity(ServerPairingActivity::class.java, replayIntent).setup().get()
        assertNull("A consumed continuation cannot recreate a pairing form", replay
            .findViewById<ViewGroup>(android.R.id.content).findViewWithTag<EditText>("pairing-code"))
        assertNull("The candidate URL is not reacquired after continuation consumption", replay
            .findViewById<ViewGroup>(android.R.id.content).findViewWithTag<EditText>("server-origin"))
        assertEquals(0, target.server.requestCount)

        // The one-time code belongs to the reviewed URL. An edit drops it even before a form ticket exists.
        origin.setText("https://edited.example/collie/")
        assertEquals("", code.text.toString())
        assertEquals(0, target.server.requestCount)
        pairingController.pause().stop()
        assertEquals("Stopped view copies are scrubbed", "", code.text.toString())
        pairingController.destroy()
        replay.finish()
        mainController.pause().stop().destroy()
        previewController.pause().stop().destroy()
        assertEquals("No endpoint is contacted by review, handoff, edit, or stop", 0,
            app.https.endpoints.sumOf { it.server.requestCount })
        assertEquals("Review and cancellation preserve the existing selected server", selected.serverId,
            (graph.dashboardNavigation.capture().selection as DashboardSelection.OneServer).serverId)
    }

    @Test fun unknownNavigationImportOpensBlankAddFormFromAllSelection() {
        val graph = app.container
        val selected = graph.serverRegistry.capture().records.single()
        val nav = graph.dashboardNavigation.capture()
        assertTrue(graph.dashboardNavigation.select(nav.revision, DashboardSelection.AllServers)
            is com.lateapex.collie.data.NavigationMutationResult.Committed)
        val target = app.https.endpoints[1]
        val source = "${target.baseUrl}pane/workspace%3Ashared-pane?h=peer&s=shared-session"
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(
            requireNotNull(LinkImportCoordinator.parseExternal(source)), null))
        val previewController = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(context).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).setup()
        val preview = previewController.get()
        assertTrue(preview.findViewById<android.view.View>(R.id.link_import_continue).performClick())
        val mainIntent = shadowOf(preview).nextStartedActivity
        assertEquals(setOf(LinkImportHandoff.EXTRA_ID), mainIntent.extras?.keySet())
        val main = Robolectric.buildActivity(DashboardActivity::class.java, mainIntent).create()
        val pairingIntent = shadowOf(main.get()).nextStartedActivity
        assertEquals(ServerPairingActivity::class.java.name, pairingIntent.component?.className)
        val pairingController = Robolectric.buildActivity(ServerPairingActivity::class.java, pairingIntent).setup()
        val form = pairingController.get().findViewById<ViewGroup>(android.R.id.content)
        assertEquals(target.baseUrl, form.findViewWithTag<EditText>("server-origin").text.toString())
        assertEquals("", form.findViewWithTag<EditText>("pairing-code").text.toString())
        assertEquals(0, app.https.endpoints.sumOf { it.server.requestCount })
        assertEquals(DashboardSelection.AllServers, graph.dashboardNavigation.capture().selection)
        assertNotNull(graph.serverRegistry.find(selected.serverId))
        pairingController.pause().stop().destroy()
        main.pause().stop().destroy()
        previewController.pause().stop().destroy()
    }

    @Test fun knownMountedNavigationRoutesToExactSavedBWithMatchingInnerIds() {
        val graph = app.container
        val selectedA = graph.serverRegistry.capture().records.single()
        val beforeSelection = graph.dashboardNavigation.capture()
        if (beforeSelection.selection != DashboardSelection.OneServer(selectedA.serverId)) {
            assertTrue(graph.dashboardNavigation.select(beforeSelection.revision,
                DashboardSelection.OneServer(selectedA.serverId)) is com.lateapex.collie.data.NavigationMutationResult.Committed)
        }
        val b = app.https.endpoints[1]
        val bOrigin = OriginValidator().requireValid(b.baseUrl)
        val bId = ServerId.random()
        val inserted = graph.serverRegistry.insert(
            SavedServer(bId, "Saved B", Connection(bOrigin, "phone B", "fixture-token-b")),
            credentialIncarnationId = UUID.randomUUID().toString(),
        ) as RegistryMutationResult.Committed
        val source = "${b.baseUrl}pane/workspace%3Ashared-pane?h=peer&s=shared-session"
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(
            requireNotNull(LinkImportCoordinator.parseExternal(source)), null))
        val previewController = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(context).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).setup()
        assertTrue(previewController.get().findViewById<android.view.View>(R.id.link_import_continue).performClick())
        val mainController = Robolectric.buildActivity(DashboardActivity::class.java,
            shadowOf(previewController.get()).nextStartedActivity).create()
        val paneIntent = shadowOf(mainController.get()).nextStartedActivity
        assertEquals(PaneActivity::class.java.name, paneIntent.component?.className)
        val decoded = (ServerNavigationEnvelope.fromIntent(paneIntent) as NavigationDecodeResult.Valid)
            .envelope.resolve(graph.serverRegistry) as DestinationResolution.Resolved
        assertEquals("A URL whose inner IDs match A still routes by exact mounted origin to B", bId,
            decoded.destination.serverId)
        assertEquals(inserted.capture.find(bId)?.credentialIncarnationId,
            decoded.destination.currentCredentialIncarnation)
        assertEquals("workspace:shared-pane", decoded.destination.target.subjectId)
        val paneController = Robolectric.buildActivity(PaneActivity::class.java, paneIntent).create()
        val pane = paneController.get()
        val destinationDelegate = PaneActivity::class.java.getDeclaredField("destination\$delegate").apply { isAccessible = true }
        val destination = (destinationDelegate.get(pane) as Lazy<*>).value as ActivityServerDestination
        val actor = requireNotNull(destination.repository.readContext())
        assertEquals("The opened PaneActivity owns B's exact saved lane", bId, destination.serverId)
        assertEquals(bOrigin, actor.connection.origin)
        assertEquals(inserted.capture.find(bId)?.credentialIncarnationId, actor.connectionIncarnation)
        assertTrue(destination.repository.isCurrent(actor))
        awaitMain { b.server.requestCount >= 2 }
        val bRequests = mutableListOf<RecordedRequest>()
        while (true) bRequests += b.server.takeRequest(150, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
        assertTrue("PaneActivity may perform real reads only through B's saved endpoint", bRequests.isNotEmpty())
        assertTrue("Every observed request is addressed to B's distinct mounted endpoint", bRequests.all {
            it.url.port == Uri.parse(b.baseUrl).port &&
                it.url.encodedPath.startsWith(requireNotNull(Uri.parse(b.baseUrl).path))
        })
        assertTrue("Every observed request carries B's saved credential", bRequests.all {
            it.headers["Authorization"] == "Bearer ${b.identity.token}"
        })
        assertFalse("Import navigation never triggers pairing", bRequests.any {
            it.url.encodedPath.endsWith("/api/pair") || it.url.encodedPath.endsWith("/api/pairing")
        })
        assertEquals("The ambient A owner receives no request", 0, app.https.endpoints[0].server.requestCount)
        paneController.destroy()
        mainController.pause().stop().destroy()
        previewController.pause().stop().destroy()
    }

    @Test
    @Config(application = EmptySavedPairingCompositionApplication::class)
    fun firstInstallOnboardingImportOffersAddWithoutBorrowingAnAmbientServer() {
        val graph = app.container
        assertTrue(graph.savedServerManagementEnabled)
        assertTrue(graph.serverRegistry.capture().records.isEmpty())
        assertEquals(DashboardSelection.AllServers, graph.dashboardNavigation.capture().selection)
        val target = app.https.endpoints[1]
        val source = "${target.baseUrl}pane/workspace%3Ashared-pane?h=peer&s=shared-session"
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(
            requireNotNull(LinkImportCoordinator.parseExternal(source)), null))
        val previewController = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(context).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).setup()
        assertTrue(previewController.get().findViewById<android.view.View>(R.id.link_import_continue).performClick())
        val mainController = Robolectric.buildActivity(DashboardActivity::class.java,
            shadowOf(previewController.get()).nextStartedActivity).create()
        val pairingIntent = shadowOf(mainController.get()).nextStartedActivity
        assertEquals(ServerPairingActivity::class.java.name, pairingIntent.component?.className)
        val pairingController = Robolectric.buildActivity(ServerPairingActivity::class.java, pairingIntent).setup()
        val form = pairingController.get().findViewById<ViewGroup>(android.R.id.content)
        assertEquals(target.baseUrl, form.findViewWithTag<EditText>("server-origin").text.toString())
        assertEquals("", form.findViewWithTag<EditText>("pairing-code").text.toString())
        assertEquals(0, app.https.endpoints.sumOf { it.server.requestCount })
        pairingController.pause().stop().destroy()
        mainController.pause().stop().destroy()
        previewController.pause().stop().destroy()
    }

    @Test fun importedPairingExplicitSubmitAddsOnlyTheReviewedEndpointAndReturnsExactReceipt() {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val target = app.https.endpoints[1]
        val source = "${target.baseUrl}settings?pair=ABCD-EF23"
        target.success("""{"token":"fixture-token-b","label":"new phone"}""")
        target.success(target.snapshotResponse())
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(
            requireNotNull(LinkImportCoordinator.parseExternal(source)), null))
        val previewController = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(context).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).setup()
        assertTrue(previewController.get().findViewById<android.view.View>(R.id.link_import_continue).performClick())
        val main = Robolectric.buildActivity(DashboardActivity::class.java,
            shadowOf(previewController.get()).nextStartedActivity).create()
        val pairingIntent = shadowOf(main.get()).nextStartedActivity
        val pairingController = Robolectric.buildActivity(ServerPairingActivity::class.java, pairingIntent).setup()
        val pairing = pairingController.get()
        val root = pairing.findViewById<ViewGroup>(android.R.id.content)
        root.findViewWithTag<EditText>("server-name").setText("Second server")
        root.findViewWithTag<EditText>("device-label").setText("phone two")
        assertEquals("No request is sent until Pair is tapped", 0, target.server.requestCount)
        root.findViewWithTag<android.view.View>("submit").performClick()
        awaitMain {
            target.server.requestCount == 2 && graph.serverRegistry.capture().records.size == 2 &&
                pairing.findViewById<ViewGroup>(android.R.id.content).findViewWithTag<android.widget.TextView>("status")?.text
                    ?.contains("saved", ignoreCase = true) == true
        }
        val records = graph.serverRegistry.capture().records
        val added = records.single { it.serverId != original.serverId }
        assertEquals(target.identity.token, added.activeConnection?.token)
        assertEquals(target.baseUrl, added.normalizedBaseUrl.value)
        assertEquals(original.credentialIncarnationId, graph.serverRegistry.find(original.serverId)?.credentialIncarnationId)
        assertEquals(0, app.https.endpoints[0].server.requestCount)
        val pairRequest = requireNotNull(target.takeRequest())
        assertEquals("/beta/collie/api/pair", pairRequest.url.encodedPath)
        val pairBody = requireNotNull(pairRequest.body).utf8()
        assertTrue("The approved code reaches only the candidate endpoint after explicit submit",
            pairBody.contains("ABCD-EF23"))
        val savedResult = requireNotNull(shadowOf(pairing).resultIntent)
        assertEquals(ServerPairingActivity.RESULT_SAVED_SERVER,
            savedResult?.getStringExtra(ServerPairingActivity.EXTRA_RESULT_KIND))
        assertEquals(added.serverId.value, savedResult?.getStringExtra(ServerPairingActivity.EXTRA_RESULT_SERVER_ID))
        assertEquals(added.credentialIncarnationId,
            savedResult?.getStringExtra(ServerPairingActivity.EXTRA_RESULT_CREDENTIAL_INCARNATION))
        assertFalse(savedResult.extras.toString().contains("fixture-token-b"))
        assertEquals(2, target.server.requestCount)
        pairingController.pause().stop().destroy()
        main.pause().stop().destroy()
        previewController.pause().stop().destroy()
    }

    @Test fun editedImportedOriginDropsCodeButExplicitNewCodeCanSaveExactEditedAdd() {
        val graph = app.container
        val original = app.https.endpoints[1]
        val edited = original
        val editedOrigin = edited.baseUrl.replace(edited.identity.mount, "/beta/other/")
        val source = "${original.baseUrl}settings?pair=ABCD-EF23"
        edited.success("""{"token":"fixture-token-c","label":"new phone"}""")
        edited.success(edited.snapshotResponse())
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(
            requireNotNull(LinkImportCoordinator.parseExternal(source)), null))
        val preview = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(context).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).setup()
        assertTrue(preview.get().findViewById<android.view.View>(R.id.link_import_continue).performClick())
        val main = Robolectric.buildActivity(DashboardActivity::class.java,
            shadowOf(preview.get()).nextStartedActivity).create()
        val pairingController = Robolectric.buildActivity(ServerPairingActivity::class.java,
            shadowOf(main.get()).nextStartedActivity).setup()
        val pairing = pairingController.get()
        val root = pairing.findViewById<ViewGroup>(android.R.id.content)
        val origin = root.findViewWithTag<EditText>("server-origin")
        val code = root.findViewWithTag<EditText>("pairing-code")
        origin.setText(editedOrigin)
        assertEquals("Changing the candidate endpoint permanently clears its imported code", "", code.text.toString())
        root.findViewWithTag<EditText>("server-name").setText("Edited server")
        root.findViewWithTag<EditText>("device-label").setText("phone C")
        code.setText("MANUAL-CODE")
        assertEquals(0, original.server.requestCount)
        assertEquals(0, edited.server.requestCount)
        root.findViewWithTag<android.view.View>("submit").performClick()
        awaitMain {
            edited.server.requestCount == 2 && graph.serverRegistry.capture().records.any {
                it.normalizedBaseUrl.value == editedOrigin && it.savedServer.friendlyName == "Edited server"
            } && shadowOf(pairing).resultIntent != null
        }
        val created = graph.serverRegistry.capture().records.single { it.normalizedBaseUrl.value == editedOrigin }
        assertEquals("fixture-token-c", created.activeConnection?.token)
        assertEquals("Only the explicitly edited mount receives the two requests", 2, edited.server.requestCount)
        val pairRequest = requireNotNull(edited.server.takeRequest())
        assertEquals("/beta/other/api/pair", pairRequest.url.encodedPath)
        val pairBody = requireNotNull(pairRequest.body).utf8()
        assertTrue(pairBody.contains("MANUAL-CODE"))
        assertFalse("The imported code was dropped when the origin changed", pairBody.contains("ABCD-EF23"))
        assertEquals("/beta/other/api/snapshot", requireNotNull(edited.server.takeRequest()).url.encodedPath)
        assertFalse(requireNotNull(shadowOf(pairing).resultIntent).extras.toString().contains("fixture-token-c"))
        pairingController.pause().stop().destroy()
        main.pause().stop().destroy()
        preview.pause().stop().destroy()
    }

    @Test fun importedLocalSaveFailureRecoversThroughVisibleControlWithoutPairReplay() {
        val graph = app.container
        val target = app.https.endpoints[1]
        val source = "${target.baseUrl}settings?pair=ABCD-EF23"
        target.success("""{"token":"fixture-token-b","label":"new phone"}""")
        target.success(target.snapshotResponse())
        val writes = java.util.concurrent.atomic.AtomicInteger()
        graph.pairingAttemptMarkerStore.beforeCommitForTesting = {
            if (writes.incrementAndGet() == 3) error("controlled prepared-add journal failure")
        }
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(
            requireNotNull(LinkImportCoordinator.parseExternal(source)), null))
        val preview = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(context).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).setup()
        assertTrue(preview.get().findViewById<android.view.View>(R.id.link_import_continue).performClick())
        val main = Robolectric.buildActivity(DashboardActivity::class.java,
            shadowOf(preview.get()).nextStartedActivity).create()
        val pairingController = Robolectric.buildActivity(ServerPairingActivity::class.java,
            shadowOf(main.get()).nextStartedActivity).setup()
        val pairing = pairingController.get()
        val root = pairing.findViewById<ViewGroup>(android.R.id.content)
        root.findViewWithTag<EditText>("server-name").setText("Second server")
        root.findViewWithTag<EditText>("device-label").setText("phone two")
        root.findViewWithTag<android.view.View>("submit").performClick()
        awaitMain {
            target.server.requestCount == 1 && root.findViewWithTag<android.view.View>("recovery") != null
        }
        assertEquals("The failed local save must not replay remote pairing", 1, target.server.requestCount)
        assertEquals(0, graph.serverRegistry.capture().records.count { it.normalizedBaseUrl.value == target.baseUrl })
        graph.pairingAttemptMarkerStore.beforeCommitForTesting = {}
        root.findViewWithTag<android.view.View>("recovery").performClick()
        awaitMain {
            target.server.requestCount == 2 && graph.serverRegistry.capture().records.any {
                it.normalizedBaseUrl.value == target.baseUrl
            } && root.findViewWithTag<android.widget.TextView>("status")?.text?.contains("saved", true) == true
        }
        val created = graph.serverRegistry.capture().records.single { it.normalizedBaseUrl.value == target.baseUrl }
        assertEquals("fixture-token-b", created.activeConnection?.token)
        assertEquals("Only one bootstrap PAIR request is allowed across explicit recovery", 2,
            target.server.requestCount)
        assertTrue(graph.pairingAttemptMarkerStore.snapshot().isEmpty())
        assertEquals(created.serverId.value,
            shadowOf(pairing).resultIntent?.getStringExtra(ServerPairingActivity.EXTRA_RESULT_SERVER_ID))
        pairingController.pause().stop().destroy()
        main.pause().stop().destroy()
        preview.pause().stop().destroy()
    }

    @Test fun importedRepairUsesTheReviewedSavedRowAndAcceptsOnlyItsExactSuccessor() {
        val graph = app.container
        val endpoint = app.https.endpoints[1]
        val origin = OriginValidator().requireValid(endpoint.baseUrl)
        val id = ServerId.random()
        val old = Connection(origin, "old device", "old-token-b")
        val inserted = graph.serverRegistry.insert(
            SavedServer(id, "Saved B", old),
            credentialIncarnationId = UUID.randomUUID().toString(),
        )
        val original = (inserted as RegistryMutationResult.Committed).capture.find(id)!!
        val codeUrl = "${endpoint.baseUrl}settings?pair=ABCD-EF23"
        endpoint.success("""{"token":"fixture-token-b","label":"new phone"}""")
        endpoint.success(endpoint.snapshotResponse())
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(
            requireNotNull(LinkImportCoordinator.parseExternal(codeUrl)), null))
        val previewController = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(context).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).setup()
        assertTrue(previewController.get().findViewById<android.view.View>(R.id.link_import_continue).performClick())
        val main = Robolectric.buildActivity(DashboardActivity::class.java,
            shadowOf(previewController.get()).nextStartedActivity).create()
        val repairIntent = shadowOf(main.get()).nextStartedActivity
        assertEquals(ServerPairingActivity::class.java.name, repairIntent.component?.className)
        assertEquals("repair", repairIntent.getStringExtra(ServerPairingActivity.EXTRA_MODE))
        assertEquals(id.value, repairIntent.getStringExtra(ServerPairingActivity.EXTRA_SERVER_ID))
        assertEquals(original.credentialRevision,
            repairIntent.getLongExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_REVISION, -1L))
        assertEquals(original.credentialIncarnationId,
            repairIntent.getStringExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION))
        assertFalse(repairIntent.extras.toString().contains("ABCD-EF23"))

        val repairController = Robolectric.buildActivity(ServerPairingActivity::class.java, repairIntent).setup()
        val repair = repairController.get()
        val root = repair.findViewById<ViewGroup>(android.R.id.content)
        val code = root.findViewWithTag<EditText>("pairing-code")
        assertEquals("ABCD-EF23", code.text.toString())
        assertEquals(0, endpoint.server.requestCount)
        root.findViewWithTag<EditText>("device-label").setText("replacement phone")
        root.findViewWithTag<android.view.View>("submit").performClick()
        awaitMain {
            val current = graph.serverRegistry.find(id)
            endpoint.server.requestCount == 2 && current?.credentialRevision == original.credentialRevision + 1 &&
                current.credentialIncarnationId != original.credentialIncarnationId &&
                shadowOf(repair).resultIntent != null
        }
        val replacement = requireNotNull(graph.serverRegistry.find(id))
        assertEquals(id, replacement.serverId)
        assertEquals(origin, replacement.normalizedBaseUrl)
        assertEquals("fixture-token-b", replacement.activeConnection?.token)
        assertNotEquals(original.credentialIncarnationId, replacement.credentialIncarnationId)
        assertEquals(0, app.https.endpoints[0].server.requestCount)
        val result = requireNotNull(shadowOf(repair).resultIntent)
        assertEquals(ServerPairingActivity.RESULT_SAVED_SERVER, result.getStringExtra(ServerPairingActivity.EXTRA_RESULT_KIND))
        assertEquals(id.value, result.getStringExtra(ServerPairingActivity.EXTRA_RESULT_SERVER_ID))
        assertEquals(replacement.credentialIncarnationId,
            result.getStringExtra(ServerPairingActivity.EXTRA_RESULT_CREDENTIAL_INCARNATION))
        repairController.pause().stop().destroy()
        main.pause().stop().destroy()
        previewController.pause().stop().destroy()
    }

    @Test fun importedOriginBeyondPairingBoundIsRefusedWithoutTruncatingOrContactingAnyServer() {
        val tooLongOrigin = "https://oversized.example/" + "a".repeat(2050) + "/"
        val source = "${tooLongOrigin}settings?pair=ABCD-EF23"
        val candidate = requireNotNull(LinkImportCoordinator.parseExternal(source))
        val previewId = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, null))
        val previewController = Robolectric.buildActivity(LinkImportActivity::class.java,
            LinkImportActivity.intent(context).putExtra(LinkImportHandoff.EXTRA_ID, previewId)).setup()
        assertTrue(previewController.get().findViewById<android.view.View>(R.id.link_import_continue).performClick())
        val main = Robolectric.buildActivity(DashboardActivity::class.java,
            shadowOf(previewController.get()).nextStartedActivity).create()
        val pairingIntent = shadowOf(main.get()).nextStartedActivity
        val pairing = Robolectric.buildActivity(ServerPairingActivity::class.java, pairingIntent).create().get()
        assertNull("The oversized source never becomes a clipped editable origin",
            pairing.findViewById<ViewGroup>(android.R.id.content).findViewWithTag<EditText>("server-origin"))
        val unavailable = pairing.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        assertEquals(pairing.getString(R.string.server_pairing_failure_unavailable),
            (unavailable.getChildAt(0) as android.widget.TextView).text.toString())
        assertEquals(0, app.https.endpoints.sumOf { it.server.requestCount })
        pairing.finish()
        main.pause().stop().destroy()
        previewController.pause().stop().destroy()
    }

    private fun awaitMain(check: () -> Boolean) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        assertTrue("The real import and pairing Activity flow settles", check())
    }
}
