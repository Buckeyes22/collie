package com.lateapex.collie.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.CommittedConnectionSnapshot
import com.lateapex.collie.data.ConnectionStore
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class SettingsControlCopyRetirementTest {
    private class Fixture(
        private val holdDevices: Boolean = false,
        private val showRepairAction: Boolean = false,
    ) : AutoCloseable {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val connection = Connection(CollieOrigin("https://settings-copy.fixture/"), "phone", "controlled-settings-token")
        private val incarnation = UUID.randomUUID().toString()
        private val store = object : ConnectionStore {
            override val connection = MutableStateFlow<Connection?>(this@Fixture.connection)
            override fun captureCommitted() = CommittedConnectionSnapshot(1, incarnation, connection.value)
            override fun save(connection: Connection) { error("No pairing") }
            override fun clear() { connection.value = null }
        }
        var requests = 0
        private val replies = LinkedBlockingQueue<Any>()
        private val api = requireNotNull(CollieApi::class.java.cast(Proxy.newProxyInstance(
            CollieApi::class.java.classLoader, arrayOf(CollieApi::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "toString" -> "SettingsCopyFixtureApi"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "devices" -> {
                    requests++
                    if (holdDevices) {
                        replies.add(requireNotNull(args?.last()))
                        kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                    } else if (showRepairAction) {
                        ApiResult.Success(DevicesResponse(true, current = null, devices = emptyList()), 200)
                    } else ApiResult.Failure(ApiFailure.Network("Controlled devices unavailable"))
                }
                "config" -> { requests++; ApiResult.Success(BridgeConfigResponse(), 200) }
                else -> { requests++; ApiResult.Failure(ApiFailure.Network("Controlled Settings read unavailable")) }
            }
        }))
        private val responseFixture = CollieRepository(api, store, OriginValidator())
        private val legacy = LegacyActivityFixture(app).apply { installRepository(responseFixture) }
        val repository get() = requireNotNull(LegacyFixtureDependencies.repository(app.container, legacy.owner))
        fun settingsIntent() = legacy.owner.envelope(NavigationTarget(NavigationTargetKind.SERVER_SETTINGS))
            .putOn(android.content.Intent(app, SettingsActivity::class.java))
        fun replyDevices(label: String) {
            val continuation = requireNotNull(replies.poll(5, TimeUnit.SECONDS))
            continuation.javaClass.getMethod("resumeWith", Any::class.java).apply { isAccessible = true }
                .invoke(continuation, devices(label))
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun retire() { repository.selectScope(Scope(host = "different-host")); shadowOf(Looper.getMainLooper()).idle() }
        override fun close() { responseFixture.dispose(); legacy.close() }
    }

    @Test fun originalActorRetirementScrubsPrivateRowsAndRetiresRepairAndWatchButtons() {
        Fixture().use { f ->
            val controller = Robolectric.buildActivity(SettingsActivity::class.java, f.settingsIntent())
            controller.create().start().resume()
            try {
                val activity = controller.get()
                val controls = controls(activity)
                controls.renderDevices(devices("private peer label"), true)
                controls.renderCacheWatchList(ApiResult.Success(CacheWatchListResponse(listOf(
                    CacheWatchEntry("private-watch-id", "private watch label"),
                )), 200))
                assertNull("Pairing secrets belong only to the isolated form", activity.findViewById<EditText>(R.id.settings_pair_code))
                assertNull(activity.findViewById<EditText>(R.id.settings_pair_label))
                val row = descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.contains("private peer label") }
                val submit = activity.findViewById<View>(R.id.settings_pair_button)
                val forget = descendants(activity.window.decorView).filterIsInstance<TextView>().first { it.text.toString() == "Forget watch" }
                setField(controls, "revokeConfirming", "private peer label")
                f.retire()
                assertEquals("", row.text.toString())
                assertNull(field(controls, "revokeConfirming"))
                assertFalse(descendants(activity.window.decorView).filterIsInstance<TextView>().any { it.text.contains("private") })
                val before = f.requests
                submit.performClick(); forget.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(before, f.requests)
                assertNull("A retired Repair gesture cannot open another owner", shadowOf(activity).nextStartedActivity)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun isolatedRepairFormOpenedFromSettingsErasesCodeAndLabelOnStop() {
        Fixture(showRepairAction = true).use { f ->
            val controller = Robolectric.buildActivity(SettingsActivity::class.java, f.settingsIntent())
                .create().start().resume().visible()
            try {
                val settings = controller.get()
                assertNull(settings.findViewById<EditText>(R.id.settings_pair_code))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var repairAction: View? = null
                while (repairAction == null && System.nanoTime() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    repairAction = settings.findViewById(R.id.settings_pair_button)
                    if (repairAction == null) Thread.sleep(5)
                }
                assertNotNull("A positive current device-list response exposes the visible Settings repair action", repairAction)
                val visibleRepairAction = requireNotNull(repairAction)
                assertTrue(visibleRepairAction.isShown)
                assertEquals(settings.getString(R.string.ms029_repair), (visibleRepairAction as TextView).text.toString())
                visibleRepairAction.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                val launch = requireNotNull(shadowOf(settings).nextStartedActivity)
                assertEquals(ServerPairingActivity::class.java.name, launch.component!!.className)
                val original = ActivityServerDestination.retain(settings, f.app.container)
                assertEquals(original.serverId!!.value, launch.getStringExtra(ServerPairingActivity.EXTRA_SERVER_ID))
                assertEquals(original.credentialIncarnation,
                    launch.getStringExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION))
                val repair = Robolectric.buildActivity(ServerPairingActivity::class.java, launch).create().start().resume()
                try {
                    val content = repair.get().window.decorView
                    val code = requireNotNull(content.findViewWithTag<EditText>("pairing-code"))
                    val label = requireNotNull(content.findViewWithTag<EditText>("device-label"))
                    val submit = requireNotNull(content.findViewWithTag<View>("submit"))
                    code.setText("ABCD-EF23"); label.setText("private draft")
                    assertFalse(code.isSaveEnabled); assertFalse(label.isSaveEnabled)
                    val registry = f.app.container.serverRegistry.capture()
                    val navigation = f.app.container.dashboardNavigation.capture()
                    repair.pause().stop()
                    assertEquals("", code.text.toString()); assertEquals("", label.text.toString())
                    val before = f.requests
                    submit.performClick(); shadowOf(Looper.getMainLooper()).idle()
                    assertEquals(before, f.requests)
                    assertEquals(registry, f.app.container.serverRegistry.capture())
                    assertEquals(navigation, f.app.container.dashboardNavigation.capture())
                } finally { repair.destroy() }
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun heldRefreshFromStoppedPresentationCannotRepaintAfterResume() {
        Fixture(holdDevices = true).use { f ->
            val controller = Robolectric.buildActivity(SettingsActivity::class.java, f.settingsIntent())
            controller.create().start().resume()
            try {
                controller.pause().stop().start().resume()
                f.replyDevices("private old device")
                assertFalse(descendants(controller.get().window.decorView).filterIsInstance<TextView>().any { it.text.contains("private old device") })
                f.replyDevices("current device")
                assertTrue(descendants(controller.get().window.decorView).filterIsInstance<TextView>().any { it.text.contains("current device") })
            } finally { controller.pause().stop().destroy() }
        }
    }

    private fun controls(activity: SettingsActivity) = field(activity, "serverControls") as SettingsServerControls
    private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).run { isAccessible = true; get(target) }
    private fun setField(target: Any, name: String, value: Any?) = target.javaClass.getDeclaredField(name).run { isAccessible = true; set(target, value) }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
    companion object {
        private fun devices(label: String) = ApiResult.Success(DevicesResponse(true, devices = listOf(
            DeviceRecord(label, 0, 0, false),
        )), 200)
    }
}
