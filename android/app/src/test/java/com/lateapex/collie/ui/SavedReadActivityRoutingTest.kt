package com.lateapex.collie.ui

import android.os.Looper
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.ServerConnectionWitness
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import com.lateapex.collie.network.FilesTarget
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

/** Actual Activities, production registry/factory/repositories/API and mounted TLS endpoints. */
@RunWith(RobolectricTestRunner::class)
class SavedReadActivityRoutingTest {
    private val scope = Scope(host = "peer", session = "same-session")

    @Test fun ownedClearTopDeliveryStartsFreshDashboardWithoutOverwritingOriginalRetainedOwner() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val a = insert(app, https.endpoints[0])
            val b = insert(app, https.endpoints[1])
            val original = ServerNavigationEnvelope(a.serverId,
                NavigationTarget(NavigationTargetKind.SERVER_HOME, scope), a.credentialIncarnationId)
                .putOn(android.content.Intent(app, DashboardActivity::class.java))
            val activity = Robolectric.buildActivity(DashboardActivity::class.java, original).create()
            try {
                val retained = ActivityServerDestination.retain(activity.get(), app.container)
                val incoming = ServerNavigationEnvelope(b.serverId,
                    NavigationTarget(NavigationTargetKind.SERVER_HOME, Scope(host = "other-peer")), b.credentialIncarnationId)
                    .putOn(android.content.Intent(app, DashboardActivity::class.java).addFlags(
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
                activity.newIntent(incoming)
                assertSame(retained, ActivityServerDestination.retain(activity.get(), app.container))
                assertEquals(a.serverId, (ServerNavigationEnvelope.fromIntent(activity.get().intent) as NavigationDecodeResult.Valid).envelope.serverId)
                val fresh = shadowOf(activity.get()).nextStartedActivity
                val address = (ServerNavigationEnvelope.fromIntent(fresh) as NavigationDecodeResult.Valid).envelope
                assertEquals(b.serverId, address.serverId)
                assertEquals("other-peer", address.target.scope.host)
                assertEquals(0, fresh.flags and (android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
                assertTrue(activity.get().isFinishing)
            } finally { activity.destroy(); app.container.serverRuntimeManager.close() }
        }
    }

    @Test fun equalPaneIdsKeepBodiesAndChildLanesWithTheirOriginalSavedOwnersAcrossRecreation() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val a = insert(app, https.endpoints[0])
            val b = insert(app, https.endpoints[1])
            https.endpoints[0].success(source("private-source-a"))
            https.endpoints[1].success(source("private-source-b"))
            val first = Robolectric.buildActivity(FilesActivity::class.java, ServerNavigationEnvelope(
                a.serverId, NavigationTarget(NavigationTargetKind.FILES, scope, subjectId = "same-pane", resourceId = "src/a.kt"),
                a.credentialIncarnationId,
            ).putOn(FilesActivity.intent(app, FilesTarget.Pane("same-pane"), scope, path = "src/a.kt"))).create().start().resume()
            val second = Robolectric.buildActivity(FilesActivity::class.java, ServerNavigationEnvelope(
                b.serverId, NavigationTarget(NavigationTargetKind.FILES, scope, subjectId = "same-pane", resourceId = "src/a.kt"),
                b.credentialIncarnationId,
            ).putOn(FilesActivity.intent(app, FilesTarget.Pane("same-pane"), scope, path = "src/a.kt"))).create().start().resume()
            try {
                await { texts(first.get().window.decorView).any { it.contains("private-source-a") } &&
                    texts(second.get().window.decorView).any { it.contains("private-source-b") } }
                assertFalse(texts(first.get().window.decorView).any { it.contains("private-source-b") })
                assertFalse(texts(second.get().window.decorView).any { it.contains("private-source-a") })
                val laneA = ActivityServerDestination.retain(first.get(), app.container)
                val laneB = ActivityServerDestination.retain(second.get(), app.container)
                assertNotSame(laneA.repository, laneB.repository)
                assertNotSame(laneA.imageLoader, laneB.imageLoader)
                assertEquals(a.serverId, laneA.repository.readContext()!!.committedServerId)
                assertEquals(b.serverId, laneB.repository.readContext()!!.committedServerId)
                first.recreateWithoutVisibleFrameDrain()
                assertSame(laneA, ActivityServerDestination.retain(first.get(), app.container))
                await { texts(first.get().window.decorView).any { it.contains("private-source-a") } }
                assertEquals("Bearer ${https.endpoints[0].identity.token}", https.endpoints[0].takeRequest()!!.headers["Authorization"])
                assertEquals("Bearer ${https.endpoints[1].identity.token}", https.endpoints[1].takeRequest()!!.headers["Authorization"])
            } finally {
                first.pause().stop().destroy()
                second.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun actualChangesCurrentSourceClickOpensFreshOwnedFilesLaneWithoutBorrowingItsParentActor() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val a = insert(app, https.endpoints[0])
            insert(app, https.endpoints[1])
            val endpoint = https.endpoints[0]
            endpoint.success("""{"paneId":"same-pane","workspaceLabel":"Same","available":true,"root":"/repo","repos":[{"relPath":".","name":"repo","files":[{"path":"src/a.kt","status":"M","added":1,"removed":0,"binary":false}]}],"truncated":false,"depthLimited":false,"clean":[]}""")
            val parent = Robolectric.buildActivity(ChangesActivity::class.java, ServerNavigationEnvelope(
                a.serverId, NavigationTarget(NavigationTargetKind.CHANGES, scope, subjectId = "same-pane"),
                a.credentialIncarnationId,
            ).putOn(ChangesActivity.intentForPane(app, "same-pane", scope, "Same pane"))).create().start().resume()
            var child: org.robolectric.android.controller.ActivityController<FilesActivity>? = null
            try {
                await { find(parent.get().window.decorView, "M  src/a.kt") != null }
                endpoint.success("""{"paneId":"same-pane","workspaceLabel":"Same","available":true,"repo":".","path":"src/a.kt","status":"M","binary":false,"directory":false,"truncated":false,"diff":"+new line\n"}""")
                find(parent.get().window.decorView, "M  src/a.kt")!!.performClick()
                val label = app.getString(R.string.changes_open_current_source)
                await { find(parent.get().window.decorView, label) != null }
                endpoint.success(source("exact-owner-current-source"))
                find(parent.get().window.decorView, label)!!.performClick()
                val intent = shadowOf(parent.get()).nextStartedActivity
                val decoded = ServerNavigationEnvelope.fromIntent(intent) as NavigationDecodeResult.Valid
                assertEquals(a.serverId, decoded.envelope.serverId)
                assertEquals(a.credentialIncarnationId, decoded.envelope.expectedCredentialIncarnation)
                val openedChild = Robolectric.buildActivity(FilesActivity::class.java, intent).create().start().resume()
                child = openedChild
                await { texts(openedChild.get().window.decorView).any { it.contains("exact-owner-current-source") } }
                val original = ActivityServerDestination.retain(parent.get(), app.container)
                val fresh = ActivityServerDestination.retain(openedChild.get(), app.container)
                assertNotSame(original.repository, fresh.repository)
                assertNotSame(original.repository.readContext()!!.laneId, fresh.repository.readContext()!!.laneId)
                assertEquals(a.serverId, fresh.repository.readContext()!!.committedServerId)
                repeat(3) {
                    val request = endpoint.takeRequest()!!
                    assertEquals("Bearer ${endpoint.identity.token}", request.headers["Authorization"])
                    assertTrue(request.target.startsWith(endpoint.identity.mount))
                }
                assertNull(https.endpoints[1].takeRequest(20, TimeUnit.MILLISECONDS))
            } finally {
                child?.pause()?.stop()?.destroy()
                parent.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun paneProcessControlsStayOnEachSavedServerForEqualPaneIds() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val a = insert(app, https.endpoints[0])
            val b = insert(app, https.endpoints[1])
            // Process diagnostics require an explicit positive capability from each owner.
            https.endpoints[0].success("""{"mux":{"capabilities":{"paneProcesses":true}}}""")
            https.endpoints[1].success("""{"mux":{"capabilities":{"paneProcesses":true}}}""")
            https.endpoints[0].success("""{"ok":true,"paneId":"same-pane","foregroundCwd":"/private/a","processes":[{"pid":1,"name":"sh","cmdline":"marker-a","cwd":"/private/a"}]}""")
            https.endpoints[1].success("""{"ok":true,"paneId":"same-pane","foregroundCwd":"/private/b","processes":[{"pid":2,"name":"sh","cmdline":"marker-b","cwd":"/private/b"}]}""")
            val first = Robolectric.buildActivity(PaneProcessesActivity::class.java, ServerNavigationEnvelope(
                a.serverId, NavigationTarget(NavigationTargetKind.PANE_PROCESSES, scope, subjectId = "same-pane"), a.credentialIncarnationId,
            ).putOn(PaneProcessesActivity.intent(app, com.lateapex.collie.domain.PaneAddress(scope, "same-pane")))).create().start().resume()
            val second = Robolectric.buildActivity(PaneProcessesActivity::class.java, ServerNavigationEnvelope(
                b.serverId, NavigationTarget(NavigationTargetKind.PANE_PROCESSES, scope, subjectId = "same-pane"), b.credentialIncarnationId,
            ).putOn(PaneProcessesActivity.intent(app, com.lateapex.collie.domain.PaneAddress(scope, "same-pane")))).create().start().resume()
            try {
                await { texts(first.get().window.decorView).any { it.contains("marker-a") } && texts(second.get().window.decorView).any { it.contains("marker-b") } }
                assertTrue(texts(first.get().window.decorView).any { it.contains("https://") })
                assertFalse(texts(first.get().window.decorView).any { it.contains("marker-b") || it.contains("/private/b") })
                assertFalse(texts(second.get().window.decorView).any { it.contains("marker-a") || it.contains("/private/a") })
                repeat(2) { index ->
                    val endpoint = https.endpoints[index]
                    repeat(2) {
                        val request = endpoint.takeRequest()!!
                        assertEquals("Bearer ${endpoint.identity.token}", request.headers["Authorization"])
                        assertTrue(request.target.startsWith(endpoint.identity.mount))
                    }
                }
            } finally {
                first.pause().stop().destroy()
                second.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun settingsDisconnectConfirmationCannotRetireAReplacementCredential() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val a = insert(app, https.endpoints[0])
            val envelope = ServerNavigationEnvelope(a.serverId,
                NavigationTarget(NavigationTargetKind.SERVER_SETTINGS, scope), a.credentialIncarnationId)
            val controller = Robolectric.buildActivity(SettingsActivity::class.java,
                envelope.putOn(SettingsActivity.intent(app))).create()
            try {
                val activity = controller.get()
                activity.findViewById<View>(R.id.disconnect_button).performClick()
                val dialog = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
                assertTrue(texts(dialog.window!!.decorView).any { it == "Same server name · ${https.endpoints[0].baseUrl}" })

                val before = requireNotNull(app.container.serverRegistry.find(a.serverId))
                val witness = ServerConnectionWitness(a.serverId, before.credentialRevision,
                    before.credentialIncarnationId, before.activeConnection)
                val successor = Connection(before.normalizedBaseUrl, "replacement-phone", "replacement-token")
                assertTrue(app.container.serverRegistry.replaceCredential(witness, successor) is RegistryMutationResult.Committed)

                val confirm = findText(dialog.window!!.decorView, activity.getString(R.string.settings_disconnect))
                requireNotNull(confirm).performClick()
                val after = requireNotNull(app.container.serverRegistry.find(a.serverId))
                assertSame(successor, after.activeConnection)
                assertEquals("Same server name", after.savedServer.friendlyName)
            } finally {
                controller.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun settingsCacheWatchPaneLinkCarriesTheExactSavedDestination() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val a = insert(app, https.endpoints[0])
            val endpoint = https.endpoints[0]
            endpoint.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = if (request.url.encodedPath.endsWith("/notifications/cache-watch/list"))
                        """{"entries":[{"id":"watch-a","label":"Watch A","host":"peer","session":"same-session","paneId":"same-pane"}]}"""
                    else "{}"
                    return MockResponse.Builder().setHeader("Content-Type", "application/json").body(body).build()
                }
            }
            val envelope = ServerNavigationEnvelope(a.serverId,
                NavigationTarget(NavigationTargetKind.SERVER_SETTINGS, scope), a.credentialIncarnationId)
            val controller = Robolectric.buildActivity(SettingsActivity::class.java,
                envelope.putOn(SettingsActivity.intent(app))).create().start().resume()
            try {
                val activity = controller.get()
                await { findText(activity.window.decorView, "Watch A · peer · same-session") != null }
                findText(activity.window.decorView, "Watch A · peer · same-session")!!.performClick()
                val child = shadowOf(activity).nextStartedActivity
                val decoded = ServerNavigationEnvelope.fromIntent(child) as NavigationDecodeResult.Valid
                assertEquals(a.serverId, decoded.envelope.serverId)
                assertEquals(a.credentialIncarnationId, decoded.envelope.expectedCredentialIncarnation)
                assertEquals(NavigationTargetKind.PANE, decoded.envelope.target.kind)
                assertEquals("same-pane", decoded.envelope.target.subjectId)
                assertEquals(scope, decoded.envelope.target.scope)
            } finally {
                controller.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    private fun configuredApplication(https: MultiEndpointHttpsFixture): CollieApplication {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        installControlReceiptFixtureCipher(app.container)
        app.container.serverRegistry.javaClass.getDeclaredField("cipher").apply {
            isAccessible = true
            set(app.container.serverRegistry, AgentFixtureCipher())
        }
        val factory = runtimeFactoryForFixture(app.container)
        factory.javaClass.getDeclaredField("sharedHttpClient").apply { isAccessible = true; set(factory, https.client) }
        return app
    }

    private fun insert(app: CollieApplication, endpoint: MultiEndpointHttpsFixture.Endpoint) =
        (app.container.serverRegistry.insert(SavedServer(ServerId.random(), "Same server name", Connection(
            app.container.originValidator.requireValid(endpoint.baseUrl), "phone", endpoint.identity.token,
        ))) as RegistryMutationResult.Committed).capture.records.last()

    private fun source(text: String) = """{"paneId":"same-pane","available":true,"root":"/repo","path":"src/a.kt","size":${text.length},"mtimeMs":12.5,"binary":false,"truncated":false,"text":"$text"}"""
    private fun texts(view: View): List<String> = buildList {
        if (view is TextView) add(view.text.toString())
        if (view is ViewGroup) repeat(view.childCount) { addAll(texts(view.getChildAt(it))) }
    }
    private fun findText(view: View, value: String): View? {
        if (view is TextView && view.text.toString() == value) return view
        if (view is ViewGroup) repeat(view.childCount) { findText(view.getChildAt(it), value)?.let { found -> return found } }
        return null
    }
    private fun find(view: View, text: String): View? {
        if (view is TextView && view.text.toString().startsWith(text)) return view
        if (view is ViewGroup) repeat(view.childCount) { find(view.getChildAt(it), text)?.let { found -> return found } }
        return null
    }
    private fun await(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < until)
        assertTrue("Expected production Activity state did not arrive", condition())
    }

    private fun org.robolectric.android.controller.ActivityController<FilesActivity>.recreateWithoutVisibleFrameDrain() {
        val original = get()
        val configuration = android.content.res.Configuration(original.resources.configuration)
        configuration.orientation = if (configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
            android.content.res.Configuration.ORIENTATION_PORTRAIT else android.content.res.Configuration.ORIENTATION_LANDSCAPE
        configurationChange(configuration)
        assertNotSame("Configuration change replaces the actual Activity", original, get())
    }
}
