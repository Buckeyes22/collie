package com.lateapex.collie.ui

import android.os.Looper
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
    private class Fixture(private val holdInventory: Boolean = false) : AutoCloseable {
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
                    ApiResult.Success(BridgeConfigResponse(hostControl = HostControlResponse(capabilities = mapOf("plugins" to true))), 200)
                }
                "snapshot" -> {
                    requests++
                    ApiResult.Success(SnapshotResponse("connected", device = DeviceAuthorization(true, "phone", true),
                        agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
                }
                "hostPlugins" -> if (holdInventory) {
                    inventoryReplies.add(requireNotNull(args?.last()))
                    kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                } else ApiResult.Success(HostPluginsResponse(true, emptyList()), 200)
                else -> {
                    requests++
                    if (method.name.startsWith("plan") || method.name.startsWith("apply")) mutations++
                    ApiResult.Failure(ApiFailure.Network("Controlled plugin read unavailable"))
                }
            }
        })
        private val responseRepository = CollieRepository(api, store, OriginValidator())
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

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun await(condition: () -> Boolean) {
        val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < until)
        assertTrue("Timed out waiting for fixture write authority", condition())
    }
}
