package com.lateapex.collie.ui

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/** Saved registry credentials, lane snapshots, controls and POSTs over the real TLS API client. */
@RunWith(RobolectricTestRunner::class)
class SavedWritableControlsRoutingTest {
    private val scope = Scope(host = "peer")

    @Test fun savedIntegrationsSnapshotAuthorizesExactlyItsOwnerBeforePlannedAndConfirmedPost() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val owner = insert(app, https.endpoints[0])
            insert(app, https.endpoints[1])
            val requests = serveControls(https.endpoints[0], authorized = true, integration = true)
            val envelope = ServerNavigationEnvelope(owner.serverId,
                NavigationTarget(NavigationTargetKind.INTEGRATIONS, scope), owner.credentialIncarnationId)
            val controller = Robolectric.buildActivity(IntegrationsActivity::class.java,
                envelope.putOn(Intent(app, IntegrationsActivity::class.java))).create().start().resume()
            try {
                val activity = controller.get()
                await { findButton(activity.window.decorView, app.getString(R.string.host_integration_install)) != null }
                findButton(activity.window.decorView, app.getString(R.string.host_integration_install))!!.performClick()
                await { ShadowDialog.getLatestDialog()?.isShowing == true }
                val confirmation = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                await { confirmation.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled }
                assertTrue("The confirmation identifies the saved owner", confirmation.findViewById<TextView>(android.R.id.message)?.text.toString().contains("Same saved name"))
                confirmation.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
                await { requests.any { it.method == "POST" && it.path.endsWith("/api/host/integrations/codex/install") } }

                val ownerRequests = requests.toList()
                assertTrue(ownerRequests.any { it.path.endsWith("/api/snapshot") && it.method == "GET" })
                assertTrue(ownerRequests.any { it.path.endsWith("/api/host/integrations/codex/install/plan") && it.method == "POST" })
                assertTrue(ownerRequests.any { it.path.endsWith("/api/host/integrations/codex/install") && it.method == "POST" })
                assertTrue(ownerRequests.all { it.authorization == "Bearer ${https.endpoints[0].identity.token}" })
                assertEquals(0, https.endpoints[1].server.requestCount)
            } finally {
                controller.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun readOnlySavedIntegrationsRemainReadableButHaveNoWriteControlOrPost() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val owner = insert(app, https.endpoints[0])
            val requests = serveControls(https.endpoints[0], authorized = false, integration = true)
            val envelope = ServerNavigationEnvelope(owner.serverId,
                NavigationTarget(NavigationTargetKind.INTEGRATIONS, scope), owner.credentialIncarnationId)
            val controller = Robolectric.buildActivity(IntegrationsActivity::class.java,
                envelope.putOn(Intent(app, IntegrationsActivity::class.java))).create().start().resume()
            try {
                val activity = controller.get()
                await { findButton(activity.window.decorView, app.getString(R.string.host_integration_install)) != null }
                val button = findButton(activity.window.decorView, app.getString(R.string.host_integration_install))!!
                assertFalse("Read-only owner cannot plan or apply an integration change", button.isEnabled)
                assertTrue(requests.any { it.path.endsWith("/api/snapshot") && it.method == "GET" })
                assertTrue(requests.none { it.method == "POST" })
                assertTrue(requests.all { it.authorization == "Bearer ${https.endpoints[0].identity.token}" })
            } finally {
                controller.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun explicitNullHostEnvelopeCannotBeOverriddenByHostExtra() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val owner = insert(app, https.endpoints[0])
            insert(app, https.endpoints[1])
            val intent = Intent(app, IntegrationsActivity::class.java).putExtra("host", "peer")
            val envelope = ServerNavigationEnvelope(owner.serverId,
                NavigationTarget(NavigationTargetKind.INTEGRATIONS, Scope(host = null)), owner.credentialIncarnationId)
            val controller = Robolectric.buildActivity(IntegrationsActivity::class.java, envelope.putOn(intent)).create().start().resume()
            try {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                assertEquals("The conflicting extra is refused before either saved owner is contacted", 0, https.endpoints[0].server.requestCount)
                assertEquals(0, https.endpoints[1].server.requestCount)
            } finally {
                controller.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun missingConfigDirectoryProducesAReviewablePreparationPlanOnTheSameSavedOwner() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val owner = insert(app, https.endpoints[0])
            insert(app, https.endpoints[1])
            val requests = serveControls(https.endpoints[0], authorized = true, plugin = true, missingConfig = true)
            val envelope = ServerNavigationEnvelope(owner.serverId,
                NavigationTarget(NavigationTargetKind.PLUGIN_CONFIG, scope, subjectId = "demo-plugin", resourceId = "demo-plugin"),
                owner.credentialIncarnationId)
            val controller = Robolectric.buildActivity(PluginConfigActivity::class.java,
                envelope.putOn(PluginConfigActivity.intent(app, scope, "demo-plugin"))).create().start().resume()
            try {
                val activity = controller.get()
                val prepare = activity.getString(R.string.plugin_config_prepare_dirs)
                await { findButton(activity.window.decorView, prepare)?.isEnabled == true }
                assertTrue(findButton(activity.window.decorView, prepare)!!.performClick())
                await { showingDialog(activity.getString(R.string.plugin_config_prepare_title)) }
                val review = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                assertTrue(review.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick())
                shadowOf(android.os.Looper.getMainLooper()).idle()
                assertFalse(review.isShowing)
                val observed = requests.toList()
                val listing = observed.indexOfFirst { it.path.endsWith("/demo-plugin/config") }
                val grant = observed.indexOfFirst { it.path.endsWith("/api/snapshot") }
                val plan = observed.indexOfFirst { it.path.endsWith("/demo-plugin/config/prepare/plan") }
                assertTrue(listing >= 0 && grant > listing && plan > grant)
                assertEquals(1, observed.count { it.method == "POST" })
                assertTrue(observed.all { it.authorization == "Bearer ${https.endpoints[0].identity.token}" })
                assertEquals(0, https.endpoints[1].server.requestCount)
            } finally {
                controller.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun readOnlySavedPluginConfigCanBeReadButItsEditorCannotSave() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val owner = insert(app, https.endpoints[0])
            val requests = serveControls(https.endpoints[0], authorized = false, plugin = true)
            val intent = Intent(app, PluginConfigActivity::class.java).putExtra("plugin_id", "demo-plugin")
            val envelope = ServerNavigationEnvelope(owner.serverId,
                NavigationTarget(NavigationTargetKind.PLUGIN_CONFIG, scope, subjectId = "demo-plugin", resourceId = "demo-plugin"), owner.credentialIncarnationId)
            val controller = Robolectric.buildActivity(PluginConfigActivity::class.java, envelope.putOn(intent)).create().start().resume()
            try {
                val activity = controller.get()
                await { findButton(activity.window.decorView, "prefs.json · 2 bytes") != null && !busy(activity) }
                findButton(activity.window.decorView, "prefs.json · 2 bytes")!!.performClick()
                await { showingDialog("prefs.json") }
                assertTrue("The selected file content was fetched from the query endpoint", requests.any {
                    it.path.endsWith("/api/host/plugins/demo-plugin/config") && it.file == "prefs.json" && it.method == "GET"
                })
                val editor = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                assertFalse("Read-only plugin config editor cannot plan or save", editor.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled)
                assertTrue(requests.any { it.path.endsWith("/api/snapshot") && it.method == "GET" })
                assertTrue(requests.none { it.method == "POST" })
                assertTrue(requests.all { it.authorization == "Bearer ${https.endpoints[0].identity.token}" })
            } finally {
                controller.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun stoppedPluginConfigConfirmationCannotSpendItsPlanAfterFreshSnapshotGrant() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val owner = insert(app, https.endpoints[0])
            insert(app, https.endpoints[1])
            val requests = serveControls(https.endpoints[0], authorized = true, plugin = true)
            val intent = Intent(app, PluginConfigActivity::class.java).putExtra("plugin_id", "demo-plugin")
            val envelope = ServerNavigationEnvelope(owner.serverId,
                NavigationTarget(NavigationTargetKind.PLUGIN_CONFIG, scope, subjectId = "demo-plugin", resourceId = "demo-plugin"), owner.credentialIncarnationId)
            val controller = Robolectric.buildActivity(PluginConfigActivity::class.java, envelope.putOn(intent)).create().start().resume()
            try {
                val activity = controller.get()
                val fileLabel = "prefs.json · 2 bytes"
                await { findButton(activity.window.decorView, fileLabel) != null && !busy(activity) }
                findButton(activity.window.decorView, fileLabel)!!.performClick()
                await { showingDialog("prefs.json") }
                val editorDialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                assertTrue("The current writable editor can review a save", editorDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled)
                editorDialog
                    .getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
                await {
                    requests.count { it.method == "POST" && it.path.endsWith("/api/host/plugins/demo-plugin/config/plan") } == 1 &&
                        showingDialog(app.getString(R.string.plugin_config_apply_title))
                }
                val staleDialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                val staleMessage = positiveMessage(staleDialog)

                controller.pause().stop().restart().start().resume()
                await {
                    requests.count { it.path.endsWith("/api/snapshot") && it.method == "GET" } >= 2 &&
                        requests.count { it.path.endsWith("/api/host/plugins/demo-plugin/config") && it.method == "GET" } >= 2 &&
                        findButton(activity.window.decorView, fileLabel) != null && !busy(activity) && writeAuthorityAvailable(activity)
                }
                staleMessage.sendToTarget()
                shadowOf(android.os.Looper.getMainLooper()).idle()
                assertEquals("The retired confirmation cannot apply with a newly granted snapshot", 0,
                    requests.count { it.method == "POST" && it.path.endsWith("/api/host/plugins/demo-plugin/config/apply") })
                assertEquals(1, requests.count { it.method == "POST" && it.path.endsWith("/api/host/plugins/demo-plugin/config/plan") })
                val session = PluginConfigActivity::class.java.getDeclaredField("session").apply { isAccessible = true }.get(activity) as PluginActivitySession
                assertTrue("A stale plan must not create a receipt or a new request ID", session.pendingReceipts.isEmpty())
                assertTrue("A stale callback must not erase the fresh writable screen", findButton(activity.window.decorView, fileLabel) != null)
                assertTrue(writeAuthorityAvailable(activity))

                await { findButton(activity.window.decorView, fileLabel) != null && !busy(activity) && writeAuthorityAvailable(activity) }
                findButton(activity.window.decorView, fileLabel)!!.performClick()
                await { showingDialog("prefs.json") }
                val currentEditor = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                assertTrue("The current writable editor remains actionable after restart", currentEditor.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled)
                currentEditor.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
                await {
                    requests.count { it.method == "POST" && it.path.endsWith("/api/host/plugins/demo-plugin/config/plan") } == 2 &&
                        showingDialog(app.getString(R.string.plugin_config_apply_title))
                }
                val currentDialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                positiveMessage(currentDialog).sendToTarget()
                await { requests.count { it.method == "POST" && it.path.endsWith("/api/host/plugins/demo-plugin/config/apply") } == 1 }
                assertTrue(requests.all { it.authorization == "Bearer ${https.endpoints[0].identity.token}" })
                assertEquals(0, https.endpoints[1].server.requestCount)
            } finally {
                controller.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun readOnlySavedPluginInventoryKeepsInstallAndLinkActionsDisabled() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val owner = insert(app, https.endpoints[0])
            val requests = serveControls(https.endpoints[0], authorized = false, plugin = true)
            val envelope = ServerNavigationEnvelope(owner.serverId,
                NavigationTarget(NavigationTargetKind.PLUGINS, scope), owner.credentialIncarnationId)
            val controller = Robolectric.buildActivity(PluginsActivity::class.java,
                envelope.putOn(Intent(app, PluginsActivity::class.java))).create().start().resume()
            try {
                val activity = controller.get()
                await {
                    findButton(activity.window.decorView, app.getString(R.string.plugin_install_from_github)) != null &&
                        findButton(activity.window.decorView, app.getString(R.string.plugin_link_managed)) != null
                }
                assertFalse(findButton(activity.window.decorView, app.getString(R.string.plugin_install_from_github))!!.isEnabled)
                assertFalse(findButton(activity.window.decorView, app.getString(R.string.plugin_link_managed))!!.isEnabled)
                assertTrue(requests.any { it.path.endsWith("/api/snapshot") && it.method == "GET" })
                assertTrue(requests.any { it.path.endsWith("/api/host/plugins") && it.method == "GET" })
                assertTrue(requests.none { it.method == "POST" })
                findButton(activity.window.decorView, "Demo · 1.0 · ${app.getString(R.string.host_plugins_disabled)}")!!.performClick()
                val child = shadowOf(activity).nextStartedActivity
                assertEquals(PluginDetailsActivity::class.java.name, child.component?.className)
                val childRoute = (ServerNavigationEnvelope.fromIntent(child) as NavigationDecodeResult.Valid).envelope
                assertEquals(owner.serverId, childRoute.serverId)
                assertEquals(owner.credentialIncarnationId, childRoute.expectedCredentialIncarnation)
                assertEquals("demo-plugin", childRoute.target.subjectId)
                assertEquals("demo-plugin", childRoute.target.resourceId)
            } finally {
                controller.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun savedPluginDetailsSnapshotAuthorizesMutationOnlyOnTheOriginalSavedOwner() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val owner = insert(app, https.endpoints[0])
            insert(app, https.endpoints[1])
            val requests = serveControls(https.endpoints[0], authorized = true, plugin = true)
            val intent = Intent(app, PluginDetailsActivity::class.java).putExtra("plugin_id", "demo-plugin")
            val envelope = ServerNavigationEnvelope(owner.serverId,
                NavigationTarget(NavigationTargetKind.PLUGIN, scope, subjectId = "demo-plugin", resourceId = "demo-plugin"), owner.credentialIncarnationId)
            val controller = Robolectric.buildActivity(PluginDetailsActivity::class.java, envelope.putOn(intent)).create().start().resume()
            try {
                val activity = controller.get()
                val enable = app.getString(R.string.host_plugin_enable)
                await { findButton(activity.window.decorView, enable) != null }
                assertTrue(findButton(activity.window.decorView, enable)!!.isEnabled)
                findButton(activity.window.decorView, app.getString(R.string.host_plugin_configuration))!!.performClick()
                val configIntent = shadowOf(activity).nextStartedActivity
                assertEquals(PluginConfigActivity::class.java.name, configIntent.component?.className)
                val configRoute = (ServerNavigationEnvelope.fromIntent(configIntent) as NavigationDecodeResult.Valid).envelope
                assertEquals(owner.serverId, configRoute.serverId)
                assertEquals(owner.credentialIncarnationId, configRoute.expectedCredentialIncarnation)
                assertEquals("demo-plugin", configRoute.target.subjectId)
                assertEquals("demo-plugin", configRoute.target.resourceId)
                findButton(activity.window.decorView, enable)!!.performClick()
                await { ShadowDialog.getLatestDialog()?.isShowing == true }
                val confirmation = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
                confirmation.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
                await { requests.any { it.method == "POST" && it.path.endsWith("/api/host/plugins/demo-plugin/enable") } }

                assertTrue(requests.any { it.path.endsWith("/api/snapshot") && it.method == "GET" })
                assertTrue(requests.any { it.path.endsWith("/api/host/plugins") && it.method == "GET" })
                val mutation = requests.single { it.method == "POST" && it.path.endsWith("/api/host/plugins/demo-plugin/enable") }
                assertEquals("Bearer ${https.endpoints[0].identity.token}", mutation.authorization)
                assertEquals(0, https.endpoints[1].server.requestCount)
            } finally {
                controller.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    @Test fun savedMachinesReadsItsOwnSnapshotBeforeGrantingLaneWriteAuthority() {
        MultiEndpointHttpsFixture().use { https ->
            val app = configuredApplication(https)
            val owner = insert(app, https.endpoints[0])
            val observed = ConcurrentLinkedQueue<ObservedRequest>()
            val endpoint = https.endpoints[0]
            endpoint.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.target.substringBefore('?')
                    observed += ObservedRequest(request.method, path, request.headers["Authorization"])
                    val body = when {
                        path.endsWith("/api/snapshot") -> snapshot(authorized = true)
                        path.endsWith("/api/machines") -> """{"ts":120000,"machines":[{"id":"lead","name":"Desk","isLead":true,"health":"reachable","rulesRevision":"4","machineIncarnation":"${"a".repeat(64)}"}]}"""
                        else -> "{}"
                    }
                    return MockResponse.Builder().setHeader("Content-Type", "application/json").body(body).build()
                }
            }
            val envelope = ServerNavigationEnvelope(owner.serverId,
                NavigationTarget(NavigationTargetKind.MACHINES, scope), owner.credentialIncarnationId)
            val controller = Robolectric.buildActivity(MachinesActivity::class.java,
                envelope.putOn(Intent(app, MachinesActivity::class.java))).create().start().resume()
            try {
                val activity = controller.get()
                await { activity.window.decorView.let { view -> findText(view, "Desk") } }
                val lane = ActivityServerDestination.retain(activity, app.container)
                assertTrue(lane.repository.writesAllowed(Scope(), null))
                assertTrue(observed.any { it.path.endsWith("/api/machines") && it.method == "GET" })
                assertTrue(observed.any { it.path.endsWith("/api/snapshot") && it.method == "GET" })
                assertTrue(observed.all { it.authorization == "Bearer ${endpoint.identity.token}" })
            } finally {
                controller.pause().stop().destroy()
                app.container.serverRuntimeManager.close()
            }
        }
    }

    private fun serveControls(
        endpoint: MultiEndpointHttpsFixture.Endpoint,
        authorized: Boolean,
        integration: Boolean = false,
        plugin: Boolean = false,
        missingConfig: Boolean = false,
    ): ConcurrentLinkedQueue<ObservedRequest> {
        val observed = ConcurrentLinkedQueue<ObservedRequest>()
        endpoint.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.target.substringBefore('?')
                val method = request.method
                val authorization = request.headers["Authorization"]
                observed += ObservedRequest(method, path, authorization, request.url?.queryParameter("file"))
                val body = when {
                    path.endsWith("/api/snapshot") -> snapshot(authorized)
                    path.endsWith("/api/config") -> config()
                    integration && path.endsWith("/api/host/integrations") -> integrations()
                    integration && path.endsWith("/api/host/integrations/status") -> integrations()
                    integration && path.endsWith("/api/host/agent-manifests") -> """{"ok":true,"status":{"manifests":[]}}"""
                    integration && path.endsWith("/api/host/integrations/codex/install/plan") ->
                        """{"ok":true,"plan":{"token":"plan-token","expiresAt":${System.currentTimeMillis() + 30_000},"effect":"Install Codex integration","targetIdentity":"integration:codex"}}"""
                    integration && path.endsWith("/api/host/integrations/codex/install") && method == "POST" -> {
                        val requestId = runCatching {
                            Json.parseToJsonElement(request.body?.utf8().orEmpty()).jsonObject["requestId"]?.jsonPrimitive?.content
                        }.getOrNull().orEmpty()
                        val now = System.currentTimeMillis()
                        """{"ok":true,"operation":{"schema":1,"requestId":"$requestId","state":"succeeded","capability":"integrationInstall","targetIdentity":"integration:codex","at":$now,"updatedAt":$now}}"""
                    }
                    missingConfig && path.endsWith("/demo-plugin/config") -> return MockResponse.Builder().code(428)
                        .setHeader("Content-Type", "application/json")
                        .body("""{"ok":false,"code":"plugin_config_prepare_required","effect":"Create directories"}""").build()
                    missingConfig && path.endsWith("/demo-plugin/config/prepare/plan") && method == "POST" ->
                        """{"ok":true,"plan":{"token":"00000000-0000-0000-0000-000000000001","expiresAt":${System.currentTimeMillis() + 30_000},"pluginId":"demo-plugin","effect":"Prepare directories"}}"""
                    plugin && path.endsWith("/api/host/plugins") -> plugins()
                    plugin && path.endsWith("/api/host/plugins/demo-plugin/actions") -> """{"ok":true,"actions":[]}"""
                    plugin && path.endsWith("/api/host/plugins/demo-plugin/logs") -> """{"ok":true,"logs":[]}"""
                    plugin && path.endsWith("/api/host/plugins/demo-plugin/config") && request.url?.queryParameter("file") == null -> """{"ok":true,"files":[{"id":"prefs.json","bytes":2,"revision":"${"a".repeat(64)}"}]}"""
                    plugin && path.endsWith("/api/host/plugins/demo-plugin/config") && request.url?.queryParameter("file") == "prefs.json" -> """{"ok":true,"file":{"id":"prefs.json","bytes":2,"revision":"${"a".repeat(64)}","content":"{}"}}"""
                    plugin && path.endsWith("/api/host/plugins/demo-plugin/config/plan") && method == "POST" ->
                        """{"ok":true,"plan":{"token":"00000000-0000-0000-0000-000000000001","expiresAt":${System.currentTimeMillis() + 30_000},"pluginId":"demo-plugin","file":"prefs.json","effect":"Replace plugin configuration"}}"""
                    plugin && path.endsWith("/api/host/plugins/demo-plugin/config/apply") && method == "POST" -> {
                        val requestId = runCatching {
                            Json.parseToJsonElement(request.body?.utf8().orEmpty()).jsonObject["requestId"]?.jsonPrimitive?.content
                        }.getOrNull().orEmpty()
                        val now = System.currentTimeMillis()
                        """{"ok":true,"operation":{"schema":1,"requestId":"$requestId","state":"succeeded","capability":"configuration","targetIdentity":"plugin:demo-plugin:config:prefs.json","at":$now,"updatedAt":$now}}"""
                    }
                    plugin && path.endsWith("/api/host/plugins/demo-plugin/enable") && method == "POST" -> """{"ok":true}"""
                    else -> "{}"
                }
                return MockResponse.Builder().setHeader("Content-Type", "application/json").body(body).build()
            }
        }
        return observed
    }

    private fun snapshot(authorized: Boolean) =
        """{"bridge":"fixture","device":{"enforced":true,"device":"phone","authorized":$authorized},"agents":[],"shellPanes":[],"workspaces":[],"tabs":[],"sessions":[],"ts":1}"""

    private fun config() =
        """{"hostControl":{"provider":"fixture","capabilities":{"integrations":true,"agentManifests":true,"integrationInstall":true,"integrationUninstall":true,"plugins":true,"pluginOwnerOperations":true,"configuration":true}}}"""

    private fun integrations() =
        """{"ok":true,"status":"authoritative","versionStatus":"available","integrations":[{"target":"codex","label":"Codex","command":"codex","available":true,"state":"not_installed","versionStatus":"available"}]}"""

    private fun plugins() =
        """{"ok":true,"plugins":[{"id":"demo-plugin","name":"Demo","version":"1.0","minimumHerdrVersion":"1.0","enabled":false,"source":{"kind":"local"},"actions":[],"panes":[],"warnings":[] }]}"""

    private fun configuredApplication(https: MultiEndpointHttpsFixture): CollieApplication {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        installControlReceiptFixtureCipher(app.container)
        app.container.serverRegistry.javaClass.getDeclaredField("cipher").apply { isAccessible = true }.set(app.container.serverRegistry, AgentFixtureCipher())
        val factory = runtimeFactoryForFixture(app.container)
        factory.javaClass.getDeclaredField("sharedHttpClient").apply { isAccessible = true }.set(factory, https.client)
        return app
    }

    private fun insert(app: CollieApplication, endpoint: MultiEndpointHttpsFixture.Endpoint) =
        (app.container.serverRegistry.insert(SavedServer(ServerId.random(), "Same saved name", Connection(
            app.container.originValidator.requireValid(endpoint.baseUrl), "phone", endpoint.identity.token,
        ))) as RegistryMutationResult.Committed).capture.records.last()

    private fun findButton(view: View, text: String): MaterialButton? {
        if (view is MaterialButton && view.text.toString() == text) return view
        if (view is ViewGroup) repeat(view.childCount) { findButton(view.getChildAt(it), text)?.let { found -> return found } }
        return null
    }

    private fun findText(view: View, text: String): Boolean {
        if (view is TextView && view.text.toString().contains(text)) return true
        if (view is ViewGroup) repeat(view.childCount) { if (findText(view.getChildAt(it), text)) return true }
        return false
    }

    private fun positiveMessage(dialog: androidx.appcompat.app.AlertDialog): android.os.Message {
        val controller = dialog.javaClass.getDeclaredField("mAlert").apply { isAccessible = true }.get(dialog)
        return controller.javaClass.getDeclaredField("mButtonPositiveMessage").apply { isAccessible = true }
            .get(controller) as android.os.Message
    }

    private fun showingDialog(title: String): Boolean = (ShadowDialog.getLatestDialog() as? androidx.appcompat.app.AlertDialog)
        ?.let { it.isShowing && it.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString() == title } == true

    private fun writeAuthorityAvailable(activity: PluginConfigActivity): Boolean = PluginConfigActivity::class.java
        .getDeclaredField("writeAuthorityAvailable").apply { isAccessible = true }.getBoolean(activity)

    private fun busy(activity: PluginConfigActivity): Boolean = PluginConfigActivity::class.java
        .getDeclaredField("busy").apply { isAccessible = true }.getBoolean(activity)

    private fun await(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < until)
        assertTrue("Timed out waiting for saved-owner control request or render", condition())
    }

    private data class ObservedRequest(val method: String, val path: String, val authorization: String?, val file: String? = null)
}
