package com.lateapex.collie.ui

import android.os.Looper
import android.widget.Button
import com.lateapex.collie.R
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.lang.reflect.Proxy
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class PluginCopyRetirementTest {
    @Test fun clearingAndReusingAContainerLeavesNoPhantomActions() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val container = android.widget.LinearLayout(app)
        val old = TextView(app).apply {
            setOnClickListener { fail("Retired click") }
            setOnLongClickListener { fail("Retired long press"); true }
        }
        container.addView(old)
        wipePluginViews(container)
        assertEquals(0, container.childCount)
        for (view in listOf(container, old)) {
            assertFalse(view.isClickable)
            assertFalse(view.isLongClickable)
            assertFalse(view.performClick())
        }
        val current = TextView(app).apply { setOnClickListener { text = "Opened" } }
        container.addView(current)
        assertTrue(current.performClick())
        assertEquals("Opened", current.text.toString())
    }

    /** Only used by the interactive cases. Failed responses deliberately force receipt recovery. */
    private class Controls(val authorized: Boolean = true) {
        val calls = mutableListOf<String>()
        val intents = mutableListOf<HostOperationIntent>()
        var operationId = ""
        var receiptReads = 0
        var prepareRequired = false
        var timeOutPlan = false
        var edited = ""
        private val token = UUID.randomUUID().toString()
        private val expires get() = System.currentTimeMillis() + 45_000
        private val id = "example.plugin"
        private val hash = "a".repeat(64)
        private val action = HostPluginAction("example.plugin.echo", "example.plugin.echo", id, "echo", "Echo", enabled = true, platformSupported = true)
        private var plugin = HostPlugin(id, "Example", "1", "1", enabled = true, source = HostPluginSource("local"),
            actions = listOf(action), panes = listOf(HostPluginPane("info", "Information", placement = "tab")))

        fun reply(name: String, args: Array<out Any?>): ApiResult<*> {
            calls.add(name)
            fun uncertain(request: String): ApiResult.Failure {
                operationId = request
                return ApiResult.Failure(ApiFailure.Network("Action response lost"))
            }
            val payload = when (name) {
                "hostPlugins" -> HostPluginsResponse(true, listOf(plugin))
                "hostPluginActions" -> HostPluginActionsResponse(true, listOf(action))
                "hostPluginLogs" -> HostPluginLogsResponse(true, emptyList())
                "hostPluginLinkSelections" -> HostPluginLinkSelectionsResponse(true, listOf(HostPluginLinkSelection(hash, id, "Example", "1")))
                "planHostPluginLink" -> {
                    assertEquals(hash, args[2])
                    HostPluginLinkPlanResponse(true, HostPluginLinkPlan(token, expires, id, "Example", "1", "Link managed folder"))
                }
                "planHostPluginInstall" -> {
                    assertEquals(listOf("owner", "example", "plugins/demo", "main"), args.slice(2..5))
                    HostPluginInstallPlanResponse(true, HostPluginInstallPlan(token, expires, plugin,
                        HostPluginInstallSource("owner", "example", "plugins/demo", "main", commit = "b".repeat(40)), hash, listOf("Add plugin")))
                }
                "applyHostPluginInstall" -> {
                    val request = args[2] as HostPluginInstallRequest
                    assertEquals(token, request.planToken)
                    assertEquals(hash, request.checksum)
                    return uncertain(request.requestId)
                }
                "applyHostPluginLink" -> {
                    val request = args[2] as HostPluginLinkRequest
                    assertEquals(token, request.planToken)
                    return uncertain(request.requestId)
                }
                "planHostPluginUninstall" -> HostPluginUninstallPlanResponse(true,
                    HostPluginUninstallPlan(token, expires, id, false, true, "Preserve configuration"))
                "applyHostPluginUninstall" -> {
                    val request = args[3] as HostPluginUninstallRequest
                    assertEquals(token, request.planToken)
                    return uncertain(request.requestId)
                }
                "invokeHostPluginAction" -> {
                    assertEquals(listOf(id, "echo"), args.slice(2..3))
                    HostPluginActionResponse(true, HostPluginActionResult(id, "echo", status = "succeeded"))
                }
                "openHostPluginPane" -> {
                    assertEquals(HostPluginPaneRequest("info", "tab"), args[3])
                    HostPluginPaneResponse(true, HostPluginPaneResult(id, "info", "w1:p2", "tab"))
                }
                "focusHostPluginPane", "closeHostPluginPane" -> {
                    assertEquals(listOf(id, "w1:p2"), args.slice(2..3))
                    ActionResponse(true)
                }
                "setHostPluginEnabled" -> {
                    assertEquals(id, args[2])
                    plugin = plugin.copy(enabled = args[3] as Boolean)
                    ActionResponse(true)
                }
                "hostPluginOwnerOperation" -> {
                    assertEquals(operationId, args[2])
                    val pendingChecks = if ("applyHostPluginUninstall" in calls) 3 else 2
                    val status = if (++receiptReads <= pendingChecks) "running" else "succeeded"
                    val action = when {
                        "applyHostPluginLink" in calls -> "link"
                        "applyHostPluginUninstall" in calls -> "uninstall"
                        else -> "install"
                    }
                    val removed = action == "uninstall" && status == "succeeded"
                    HostPluginOwnerOperationResponse(true,
                        HostPluginConfigOperation(1, operationId, if (status == "running") "pending" else status,
                            "pluginOwnerOperations", "plugin:$id:$action", 1, 2),
                        HostPluginOwnerOperationResult(operationId, status, plugin.takeUnless { removed }, removed))
                }
                "hostPluginConfigFiles" -> {
                    if (prepareRequired) return ApiResult.Failure(ApiFailure.Http(428, "Prepare directories", "plugin_config_prepare_required"))
                    HostPluginConfigFilesResponse(true, listOf(HostPluginConfigFile("prefs.json", 2, hash)))
                }
                "hostPluginConfig" -> HostPluginConfigResponse(true, HostPluginConfigContent("prefs.json", 2, hash, "{}"))
                "planHostPluginConfigPrepare" -> HostPluginConfigPlanResponse(true, HostPluginConfigPlan(token, expires, id, effect = "Prepare"))
                "applyHostPluginConfigPrepare" -> {
                    val request = args[3] as HostPluginConfigPrepareRequest
                    assertEquals(token, request.planToken)
                    prepareRequired = false
                    return uncertain(request.requestId)
                }
                "planHostPluginConfigEdit" -> {
                    val request = args[3] as HostPluginConfigFileRequest
                    edited = request.content
                    HostPluginConfigPlanResponse(true, HostPluginConfigPlan(token, expires, id, request.file, "Save changes"))
                }
                "applyHostPluginConfigEdit" -> {
                    val request = args[3] as HostPluginConfigApplyRequest
                    assertEquals(edited, request.content)
                    assertEquals(token, request.planToken)
                    return uncertain(request.requestId)
                }
                "controlOperation" -> {
                    assertEquals(operationId, args[2])
                    ControlOperationResponse(true, ControlOperation(1, operationId, if (++receiptReads <= 2) "pending" else "succeeded",
                        "configuration", hash, 1, 2))
                }
                "hostIntegrations", "hostIntegrationStatus" -> HostIntegrationsResponse(true, listOf(
                    HostIntegration("codex", "Codex", "codex", true, "current"),
                    HostIntegration("claude", "Claude", "claude", true, "not_installed"),
                    HostIntegration("pi", "Pi", "pi", true, "needs_repair"),
                ), "authoritative", "available")
                "applyHostOperation" -> {
                    assertEquals(intents.last(), args[2])
                    val request = args[3] as HostOperationRequest
                    assertTrue(request.confirmed)
                    assertEquals(token, request.planToken)
                    return uncertain(request.requestId)
                }
                "planHostOperation" -> {
                    val intent = args[2] as HostOperationIntent
                    intents.add(intent)
                    if (timeOutPlan) return ApiResult.Failure(ApiFailure.Timeout)
                    HostOperationPlanResponse(true, HostOperationPlan(token, expires, "Review fixture change", intent.targetIdentity))
                }
                else -> return ApiResult.Failure(ApiFailure.Network("Controlled unavailable response"))
            }
            return ApiResult.Success(payload, 200)
        }
    }

    private class Fixture(private val holdInventory: Boolean = false, private val controls: Controls? = null) : AutoCloseable {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val connection = Connection(CollieOrigin("https://plugin-copy.fixture/"), "phone", "fixture-token")
        private val incarnation = UUID.randomUUID().toString()
        private val store = object : ConnectionStore {
            override val connection = MutableStateFlow<Connection?>(this@Fixture.connection)
            override fun captureCommitted() = CommittedConnectionSnapshot(1, incarnation, connection.value)
            override fun save(connection: Connection) { error("No pairing") }
            override fun clear() { connection.value = null }
        }
        var mutations = 0
        var requests = 0
        private val inventoryReplies = java.util.concurrent.LinkedBlockingQueue<Any>()
        private val api = CollieApi::class.java.cast(Proxy.newProxyInstance(CollieApi::class.java.classLoader,
            arrayOf(CollieApi::class.java)) { proxy, method, args ->
            when (method.name) {
                "toString" -> "PluginCopyFixtureApi"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "config" -> {
                    requests++
                    ApiResult.Success(BridgeConfigResponse(
                        hostControl = HostControlResponse(capabilities = listOf("plugins", "pluginOwnerOperations", "integrations",
                            "experimentalLettaIntegration", "manifestRefresh", "manifestReload", "integrationInstall", "integrationUninstall").associateWith { true }),
                        control = ControlCapabilityResponse(mapOf("controlOperations" to true)),
                    ), 200)
                }
                "snapshot" -> {
                    requests++
                    ApiResult.Success(SnapshotResponse("connected", device = DeviceAuthorization(true, "phone", controls?.authorized ?: true),
                        agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
                }
                "hostPlugins" -> if (holdInventory) {
                    inventoryReplies.add(requireNotNull(args?.last()))
                    kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                } else controls?.reply(method.name, args.orEmpty()) ?: ApiResult.Success(HostPluginsResponse(true, emptyList()), 200)
                else -> {
                    requests++
                    if (method.name.startsWith("plan") || method.name.startsWith("apply")) mutations++
                    controls?.reply(method.name, args.orEmpty()) ?: ApiResult.Failure(ApiFailure.Network("Controlled plugin read unavailable"))
                }
            }
        })
        private val responseRepository = CollieRepository(requireNotNull(api), store, OriginValidator())
        private val legacy = LegacyActivityFixture(app).apply { installRepository(responseRepository) }
        private var destination: ActivityServerDestination? = null
        val repository get() = requireNotNull(destination).repository
        fun owned(intent: android.content.Intent, kind: NavigationTargetKind, resourceId: String? = null) =
            legacy.owner.envelope(NavigationTarget(kind, Scope(), subjectId = resourceId, resourceId = resourceId)).putOn(intent)
        fun bind(activity: androidx.appcompat.app.AppCompatActivity) {
            val actual = ActivityServerDestination.retain(activity, app.container)
            check(actual.serverId == legacy.owner.serverId && actual.credentialIncarnation == legacy.owner.credentialIncarnation)
            destination = actual
        }
        fun replyInventory(name: String) {
            val continuation = requireNotNull(inventoryReplies.poll(5, java.util.concurrent.TimeUnit.SECONDS))
            val plugin = HostPlugin("example.plugin", name, "1", "1", enabled = true,
                source = HostPluginSource("local"), actions = emptyList(), panes = emptyList())
            continuation.javaClass.getMethod("resumeWith", Any::class.java).apply { isAccessible = true }
                .invoke(continuation, ApiResult.Success(HostPluginsResponse(true, listOf(plugin)), 200))
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun retire() { repository.selectScope(Scope(host = "different-host")); shadowOf(Looper.getMainLooper()).idle() }
        override fun close() { responseRepository.dispose(); legacy.close() }
    }

    @Test fun configEditorAndRetainedPositiveAreScrubbedOnOriginalActorRetirement() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(PluginConfigActivity::class.java,
                f.owned(PluginConfigActivity.intent(f.app, Scope(), "example.plugin"), NavigationTargetKind.PLUGIN_CONFIG, "example.plugin")).create().also { f.bind(it.get()) }.start().resume()
            try {
                val activity = controller.get()
                val actor = f.repository.readContext()!!
                PluginConfigActivity::class.java.getDeclaredMethod("showEditor", String::class.java, String::class.java, ScopedReadContext::class.java)
                    .apply { isAccessible = true }.invoke(activity, "private.json", "private configuration", actor)
                val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                val editor = descendants(dialog.window!!.decorView).filterIsInstance<EditText>().single()
                val positive = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                assertEquals("private configuration", editor.text.toString())
                f.retire()
                assertFalse(dialog.isShowing)
                assertEquals("", editor.text.toString())
                val requests = f.requests
                positive.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, f.mutations)
                assertEquals(requests, f.requests)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun stoppedInventoryErasesInstallDraftAndCannotReopenItFromRetainedButton() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(PluginsActivity::class.java, f.owned(android.content.Intent(f.app, PluginsActivity::class.java), NavigationTargetKind.PLUGINS)).create().also { f.bind(it.get()) }.start().resume()
            try {
                val activity = controller.get()
                val installLabel = f.app.getString(com.lateapex.collie.R.string.plugin_install_from_github)
                await {
                    val install = descendants(activity.window.decorView)
                        .filterIsInstance<com.google.android.material.button.MaterialButton>()
                        .firstOrNull { it.text.toString() == installLabel }
                    val loading = PluginsActivity::class.java.getDeclaredField("loading").run { isAccessible = true; getBoolean(activity) }
                    install?.isEnabled == true && !loading && f.repository.writesAllowed(Scope(), null)
                }
                PluginsActivity::class.java.getDeclaredMethod("promptInstall").apply { isAccessible = true }.invoke(activity)
                val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                val fields = descendants(dialog.window!!.decorView).filterIsInstance<EditText>().toList()
                fields.forEach { it.setText("private install source") }
                val positive = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                controller.pause().stop()
                assertFalse(dialog.isShowing)
                assertTrue(fields.all { it.text.isEmpty() })
                val requests = f.requests
                positive.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, f.mutations)
                assertEquals(requests, f.requests)
            } finally { controller.destroy() }
        }
    }

    @Test fun detailLogCopiesAndOpenedPaneIdentitiesAreErasedOnRetirement() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(PluginDetailsActivity::class.java,
                f.owned(PluginDetailsActivity.intent(f.app, Scope(), "example.plugin"), NavigationTargetKind.PLUGIN, "example.plugin")).create().also { f.bind(it.get()) }.start().resume()
            try {
                val activity = controller.get()
                PluginDetailsActivity::class.java.getDeclaredMethod("message", String::class.java)
                    .apply { isAccessible = true }.invoke(activity, "private plugin stdout")
                val copied = descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.toString() == "private plugin stdout" }
                val panes = PluginDetailsActivity::class.java.getDeclaredField("openedPanes").run {
                    isAccessible = true; get(activity) as MutableMap<*, *>
                }
                PluginDetailsActivity::class.java.getDeclaredMethod("stale").apply { isAccessible = true }.invoke(activity)
                assertEquals("A normally detached log row must be scrubbed before later retirement", "", copied.text.toString())
                f.retire()
                assertEquals("", copied.text.toString())
                assertTrue(panes.isEmpty())
                assertFalse(descendants(activity.window.decorView).filterIsInstance<TextView>().any { it.text.contains("private plugin stdout") })
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun heldInventoryFromStoppedPresentationCannotPaintAfterResume() {
        Fixture(holdInventory = true).use { f ->
            val controller = Robolectric.buildActivity(PluginsActivity::class.java, f.owned(android.content.Intent(f.app, PluginsActivity::class.java), NavigationTargetKind.PLUGINS)).create().also { f.bind(it.get()) }.start().resume()
            try {
                controller.pause().stop().start().resume()
                f.replyInventory("private old inventory")
                assertFalse(descendants(controller.get().window.decorView).filterIsInstance<TextView>()
                    .any { it.text.contains("private old inventory") })
                f.replyInventory("current inventory")
                assertTrue(descendants(controller.get().window.decorView).filterIsInstance<TextView>()
                    .any { it.text.contains("current inventory") })
            } finally { controller.pause().stop().destroy() }
        }
    }

    private fun <T : androidx.appcompat.app.AppCompatActivity> screen(
        type: Class<T>, kind: NavigationTargetKind, controls: Controls = Controls(),
        block: T.(Controls, () -> Unit) -> Unit,
    ) {
        Fixture(controls = controls).use { fixture ->
            val id = "example.plugin"
            val launch = when (kind) {
                NavigationTargetKind.PLUGIN -> fixture.owned(PluginDetailsActivity.intent(fixture.app, Scope(), id), kind, id)
                NavigationTargetKind.PLUGIN_CONFIG -> fixture.owned(PluginConfigActivity.intent(fixture.app, Scope(), id), kind, id)
                else -> fixture.owned(android.content.Intent(fixture.app, type), kind)
            }
            val controller = Robolectric.buildActivity(type, launch).create().also { fixture.bind(it.get()) }.start().resume()
            try {
                controller.get().block(controls) {
                    controller.pause().stop().start().resume()
                    shadowOf(Looper.getMainLooper()).idle()
                }
            } finally { controller.pause().stop().destroy() }
        }
    }

    private fun android.app.Activity.tap(label: Int) = tap(getString(label))
    private fun android.app.Activity.tap(label: String) {
        fun find() = descendants(window.decorView).filterIsInstance<Button>().firstOrNull {
            it.isEnabled && it.text.toString() == label
        }
        await("Button " + label) { find() != null }
        assertTrue(label, requireNotNull(find()).performClick())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun dialog(): AlertDialog {
        await("Confirmation dialog") { (ShadowDialog.getLatestDialog() as? AlertDialog)?.isShowing == true }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun respond(which: Int = android.content.DialogInterface.BUTTON_POSITIVE) {
        val button = dialog().getButton(which)
        assertTrue(button.isEnabled)
        assertTrue(button.performClick())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun android.app.Activity.verifyReceipt(c: Controls, action: String, refresh: Int, restart: () -> Unit) {
        await(action) { c.operationId.isNotEmpty() }
        val config = refresh == R.string.plugin_refresh_config
        val label = getString(if (config) R.string.plugin_check_operation_receipt else R.string.plugin_check_receipt, c.operationId)
        tap(label)
        await { c.receiptReads == 1 }
        restart()
        tap(label)
        await { c.receiptReads == 2 }
        val inventory = if (config) "hostPluginConfigFiles" else "hostPlugins"
        fun reload() {
            val count = c.calls.count { it == inventory }
            tap(refresh)
            await { c.calls.count { it == inventory } > count }
        }
        val removal = action == "applyHostPluginUninstall"
        if (removal) {
            tap(label)
            await { c.receiptReads == 3 }
            reload()
        }
        tap(label)
        await { c.receiptReads == if (removal) 4 else 3 }
        if (removal) assertTrue(isFinishing) else reload()
        assertEquals(1, c.calls.count { it == action })
    }

    private fun android.app.Activity.cancelReview(c: Controls, button: Int, blocked: String) {
        tap(button)
        respond(android.content.DialogInterface.BUTTON_NEGATIVE)
        assertFalse(blocked in c.calls)
    }

    @Test fun installReviewsSourceBeforeDispatchAndRecoversWithoutResubmission() =
        screen(PluginsActivity::class.java, NavigationTargetKind.PLUGINS) { c, restart ->
            cancelReview(c, R.string.plugin_install_from_github, "planHostPluginInstall")
            tap(R.string.plugin_install_from_github)
            val fields = descendants(dialog().window!!.decorView).filterIsInstance<EditText>().toList()
            assertEquals(4, fields.size)
            fields[0].setText(" owner ")
            fields[1].setText("example")
            fields[2].setText(" plugins/demo ")
            fields[3].setText("main")
            respond()
            dialog()
            assertFalse(c.calls.contains("applyHostPluginInstall"))
            respond()
            verifyReceipt(c, "applyHostPluginInstall", R.string.plugin_refresh_plugins, restart)
            tap("Example · 1")
            assertEquals(PluginDetailsActivity::class.java.name, shadowOf(this).nextStartedActivity.component?.className)
            tap(R.string.host_plugins_back)
            assertTrue(isFinishing)
        }

    @Test fun managedLinkRequiresSelectionAndPlanConfirmation() =
        screen(PluginsActivity::class.java, NavigationTargetKind.PLUGINS) { c, restart ->
            cancelReview(c, R.string.plugin_link_managed, "planHostPluginLink")
            tap(R.string.plugin_link_managed)
            val chooser = dialog().listView
            assertEquals(1, chooser.count)
            assertTrue(chooser.performItemClick(null, 0, 0))
            shadowOf(Looper.getMainLooper()).idle()
            dialog()
            assertFalse(c.calls.contains("applyHostPluginLink"))
            respond()
            verifyReceipt(c, "applyHostPluginLink", R.string.plugin_refresh_plugins, restart)
        }

    @Test fun detailsRouteToConfigurationAndOperateOnTheOpenedPaneOnly() =
        screen(PluginDetailsActivity::class.java, NavigationTargetKind.PLUGIN) { c, _ ->
            tap(R.string.host_plugin_configuration)
            assertEquals(PluginConfigActivity::class.java.name, shadowOf(this).nextStartedActivity.component?.className)
            cancelReview(c, R.string.host_plugin_disable, "setHostPluginEnabled")
            tap(R.string.host_plugin_disable)
            respond()
            tap(R.string.host_plugin_enable)
            respond()
            assertEquals(2, c.calls.count { it == "setHostPluginEnabled" })
            cancelReview(c, R.string.host_plugin_run_action, "invokeHostPluginAction")
            tap(R.string.host_plugin_run_action)
            assertFalse(c.calls.contains("invokeHostPluginAction"))
            respond()
            await { "invokeHostPluginAction" in c.calls }
            tap(getString(R.string.plugin_open_pane, "Information"))
            tap(getString(R.string.plugin_focus_pane, "w1:p2"))
            await { "focusHostPluginPane" in c.calls }
            tap(getString(R.string.plugin_close_pane, "w1:p2"))
            await { "closeHostPluginPane" in c.calls }
            assertEquals(listOf("openHostPluginPane", "focusHostPluginPane", "closeHostPluginPane"),
                c.calls.filter { it.endsWith("HostPluginPane") })
            cancelReview(c, R.string.plugin_unlink, "unlinkHostPlugin")
            tap(R.string.plugin_unlink)
            respond()
            assertEquals(1, c.calls.count { it == "unlinkHostPlugin" })
            tap(R.string.plugin_refresh_inventory)
            tap(R.string.host_plugins_back)
            assertTrue(isFinishing)
        }

    @Test fun uninstallHasASeparateReviewAndPollingNeverReplaysRemoval() =
        screen(PluginDetailsActivity::class.java, NavigationTargetKind.PLUGIN) { c, restart ->
            cancelReview(c, R.string.plugin_uninstall, "applyHostPluginUninstall")
            tap(R.string.plugin_uninstall)
            dialog()
            assertFalse(c.calls.contains("applyHostPluginUninstall"))
            respond()
            verifyReceipt(c, "applyHostPluginUninstall", R.string.plugin_refresh_plugin, restart)
        }

    @Test fun readOnlySnapshotStillBlocksPreparationWhenDirectoriesAreMissing() =
        screen(PluginConfigActivity::class.java, NavigationTargetKind.PLUGIN_CONFIG,
            Controls(authorized = false).apply { prepareRequired = true }) { c, _ ->
            fun prepare() = descendants(window.decorView).filterIsInstance<Button>().firstOrNull {
                it.text.toString() == getString(R.string.plugin_config_prepare_dirs)
            }
            await { prepare() != null }
            assertFalse(requireNotNull(prepare()).isEnabled)
            assertTrue(c.calls.none { it.startsWith("plan") || it.startsWith("apply") })
        }

    @Test fun unavailableManifestDoesNotEnableReadOnlyIntegrationControls() =
        screen(IntegrationsActivity::class.java, NavigationTargetKind.INTEGRATIONS, Controls(authorized = false)) { c, _ ->
            val labels = listOf(R.string.host_integration_install, R.string.host_integration_uninstall,
                R.string.host_integration_repair, R.string.host_manifest_reload, R.string.host_manifest_refresh,
                R.string.host_letta_install, R.string.host_letta_uninstall).map { getString(it) }
            fun actions() = descendants(window.decorView).filterIsInstance<Button>().filter { it.text.toString() in labels }.toList()
            await { actions().size == labels.size }
            assertTrue(actions().none { it.isEnabled })
            assertTrue(c.intents.isEmpty())
        }

    @Test fun configurationPreparationRecoversFromUncertainWrite() =
        screen(PluginConfigActivity::class.java, NavigationTargetKind.PLUGIN_CONFIG, Controls().apply { prepareRequired = true }) { c, restart ->
            tap(R.string.plugin_config_prepare_dirs)
            respond()
            verifyReceipt(c, "applyHostPluginConfigPrepare", R.string.plugin_refresh_config, restart)
            tap(R.string.plugin_back)
            assertTrue(isFinishing)
        }

    @Test fun editorSubmitsReviewedContentOnceEvenAfterLostResponse() =
        screen(PluginConfigActivity::class.java, NavigationTargetKind.PLUGIN_CONFIG) { c, restart ->
            tap("prefs.json · 2 bytes")
            respond(android.content.DialogInterface.BUTTON_NEGATIVE)
            assertFalse("planHostPluginConfigEdit" in c.calls)
            tap("prefs.json · 2 bytes")
            val editor = descendants(dialog().window!!.decorView).filterIsInstance<EditText>().single()
            assertEquals("{}", editor.text.toString())
            editor.setText("{ }")
            respond()
            dialog()
            assertEquals("{ }", c.edited)
            assertFalse(c.calls.contains("applyHostPluginConfigEdit"))
            respond()
            verifyReceipt(c, "applyHostPluginConfigEdit", R.string.plugin_refresh_config, restart)
        }

    @Test fun timedOutIntegrationPlanReportsFailureAndNeedsFreshAuthorizationBeforeRetry() =
        screen(IntegrationsActivity::class.java, NavigationTargetKind.INTEGRATIONS, Controls().apply { timeOutPlan = true }) { c, restart ->
            tap(R.string.host_manifest_refresh)
            await("Plan timeout replaces invalid controls with recovery guidance") {
                descendants(window.decorView).filterIsInstance<TextView>().any {
                    it.text.toString() == getString(R.string.host_integrations_offline)
                }
            }
            assertFalse(descendants(window.decorView).filterIsInstance<Button>().any {
                it.isEnabled && it.text.toString() == getString(R.string.host_manifest_refresh)
            })
            c.timeOutPlan = false
            restart()
            tap(R.string.host_manifest_refresh)
            dialog()
            assertEquals(2, c.intents.size)
            assertEquals(c.intents.first(), c.intents.last())
            respond(android.content.DialogInterface.BUTTON_NEGATIVE)
            assertFalse(c.calls.contains("applyHostOperation"))
        }

    @Test fun integrationsPlanTheSelectedActionAndCancelWithoutApplyingIt() =
        screen(IntegrationsActivity::class.java, NavigationTargetKind.INTEGRATIONS) { c, _ ->
            val actions = listOf(
                R.string.host_integration_uninstall to HostOperationIntent(HostOperationKind.INTEGRATION, IntegrationAction.UNINSTALL, "codex"),
                R.string.host_integration_install to HostOperationIntent(HostOperationKind.INTEGRATION, IntegrationAction.INSTALL, "claude"),
                R.string.host_integration_repair to HostOperationIntent(HostOperationKind.INTEGRATION, IntegrationAction.INSTALL, "pi"),
                R.string.host_letta_install to HostOperationIntent(HostOperationKind.LETTA, IntegrationAction.INSTALL),
                R.string.host_letta_uninstall to HostOperationIntent(HostOperationKind.LETTA, IntegrationAction.UNINSTALL),
                R.string.host_manifest_reload to HostOperationIntent(HostOperationKind.MANIFEST_RELOAD),
                R.string.host_manifest_refresh to HostOperationIntent(HostOperationKind.MANIFEST_REFRESH),
            )
            for ((button, intent) in actions) {
                tap(button)
                dialog()
                assertEquals(intent, c.intents.last())
                respond(android.content.DialogInterface.BUTTON_NEGATIVE)
                assertFalse(c.calls.contains("applyHostOperation"))
            }
            tap(R.string.host_manifest_refresh)
            val dismissed = dialog()
            dismissed.cancel()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dismissed.isShowing)
            assertFalse(c.calls.contains("applyHostOperation"))
            val planned = c.intents.size
            tap(R.string.host_manifest_refresh)
            assertNotSame(dismissed, dialog())
            assertEquals(planned + 1, c.intents.size)
            assertEquals(HostOperationIntent(HostOperationKind.MANIFEST_REFRESH), c.intents.last())
            respond()
            await { c.calls.count { it == "applyHostOperation" } == 1 }
            tap(R.string.host_integrations_back)
            assertTrue(isFinishing)
        }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun await(label: String = "Fixture write authority", condition: () -> Boolean) {
        val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < until)
        assertTrue("Timed out waiting for " + label, condition())
    }
}
